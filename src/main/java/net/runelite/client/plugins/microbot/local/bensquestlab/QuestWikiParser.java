package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wikitext -> {@link QuestWikiInfo}. Pure Java: works on the cached raw pages so the parser can
 * improve without downloading anything again ({@link #VERSION} triggers a re-parse).
 *
 * <p>Formats handled (OSRS Wiki conventions):
 * <ul>
 * <li>Quest page: {@code {{Quest details|start=|startmap=x,y|difficulty=|length=|requirements=|items=|recommended=|kills=}}},
 *     walkthrough sections between ==Walkthrough== and ==Rewards==.</li>
 * <li>Quick guide: {@code {{Checklist|*step ... {{Chat option|1What's wrong?|2Yes.}}}}} bullets under === sections.</li>
 * <li>Transcript: nested {@code *} bullets with {@code '''Name:''' text}, {@code {{topt|option}}},
 *     {@code {{tselect|menu title}}}, {@code {{tcond|...}}}, {@code {{tact|...}}}, {@code {{tbox|...}}}.</li>
 * </ul>
 */
final class QuestWikiParser {
	static final int VERSION = 2;
	private static final Pattern INNER_TEMPLATE = Pattern.compile("\\{\\{([^{}]*)\\}\\}");
	private static final Pattern INNER_LINK = Pattern.compile("\\[\\[([^\\[\\]]*)\\]\\]");
	private static final Pattern EXT_LINK = Pattern.compile("\\[(?:https?:)?//[^\\s\\]]+\\s*([^\\]]*)\\]");
	private static final Pattern HEADING = Pattern.compile("^(={2,6})\\s*(.*?)\\s*\\1\\s*$");
	private static final Pattern SPEAKER = Pattern.compile("^'''([^']+?):?'''\\s*:?\\s*(.*)$");
	private static final Pattern STRATEGY = Pattern.compile("(?i)strateg|boss|fight|defeat|kill|battle|combat|delrith|elvarg");
	private static final int SECTION_CHARS = 3500;

	private QuestWikiParser() {
	}

	static QuestWikiInfo parse(String quest, String pageTitle, String page, String guideTitle, String guide,
			String transcriptTitle, String transcript) {
		QuestWikiInfo info = new QuestWikiInfo();
		info.parserVersion = VERSION;
		info.quest = quest == null ? "" : quest;
		info.page = pageTitle == null ? "" : pageTitle;
		info.quickGuidePage = guideTitle == null ? "" : guideTitle;
		info.transcriptPage = transcriptTitle == null ? "" : transcriptTitle;
		info.hasPage = page != null && !page.isEmpty();
		info.hasQuickGuide = guide != null && !guide.isEmpty();
		info.hasTranscript = transcript != null && !transcript.isEmpty();
		if (info.hasPage) {
			parseDetails(info, page);
			parseWalkthrough(info, page);
		}
		if (info.hasQuickGuide) {
			parseGuide(info, guide);
		}
		if (info.hasTranscript) {
			parseTranscript(info, transcript);
		}
		return info;
	}

	// ── quest page ──────────────────────────────────────────────────────────

	static void parseDetails(QuestWikiInfo info, String page) {
		Map<String, String> p = templateParams(page, "Quest details");
		if (p.isEmpty()) {
			return;
		}
		info.start = clean(p.getOrDefault("start", ""));
		info.difficulty = clean(p.getOrDefault("difficulty", ""));
		info.length = clean(p.getOrDefault("length", ""));
		info.description = clean(p.getOrDefault("description", ""));
		info.requirements = lines(p.get("requirements"));
		info.items = lines(p.get("items"));
		info.recommended = lines(p.get("recommended"));
		info.kills = lines(p.get("kills"));
		String map = p.getOrDefault("startmap", "").trim();
		Matcher m = Pattern.compile("(\\d{3,5})\\s*,\\s*(\\d{3,5})(?:\\s*,\\s*(\\d))?").matcher(map);
		if (m.find()) {
			info.startTile = new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
					m.group(3) == null ? 0 : Integer.parseInt(m.group(3))};
		}
	}

	static void parseWalkthrough(QuestWikiInfo info, String page) {
		String body = sectionBody(page, "Walkthrough");
		if (body.isEmpty()) {
			return;
		}
		String heading = "Walkthrough";
		int level = 2;
		StringBuilder text = new StringBuilder();
		for (String raw : body.split("\n")) {
			Matcher h = HEADING.matcher(raw.trim());
			if (h.matches()) {
				addSection(info, heading, level, text.toString());
				heading = clean(h.group(2));
				level = h.group(1).length();
				text.setLength(0);
				continue;
			}
			String t = raw.trim();
			if (t.startsWith("{|") || t.startsWith("|") || t.startsWith("!") || t.startsWith("|}")) {
				continue;
			}
			String c = clean(t.replaceFirst("^[*#:;]+", ""));
			if (!c.isEmpty()) {
				if (text.length() > 0) {
					text.append(t.startsWith("*") || t.startsWith("#") ? "\n\u2022 " : "\n");
				} else if (t.startsWith("*") || t.startsWith("#")) {
					text.append("\u2022 ");
				}
				text.append(c);
			}
		}
		addSection(info, heading, level, text.toString());
	}

	private static void addSection(QuestWikiInfo info, String heading, int level, String text) {
		String t = text.trim();
		if (t.isEmpty() || info.walkthrough.size() >= 60) {
			return;
		}
		if (t.length() > SECTION_CHARS) {
			t = t.substring(0, SECTION_CHARS) + " \u2026";
		}
		QuestWikiInfo.Section s = new QuestWikiInfo.Section(heading, level, t);
		info.walkthrough.add(s);
		if (STRATEGY.matcher(heading).find()) {
			info.strategies.add(s);
		}
	}

	// ── quick guide ─────────────────────────────────────────────────────────

	static void parseGuide(QuestWikiInfo info, String guide) {
		String body = sectionBody(guide, "Walkthrough");
		if (body.isEmpty()) {
			body = guide;
		}
		body = body.replace("{{Checklist|", "\n");
		String section = "";
		Set<String> seen = new LinkedHashSet<>();
		for (String raw : body.split("\n")) {
			String t = raw.trim();
			Matcher h = HEADING.matcher(t);
			if (h.matches()) {
				section = clean(h.group(2));
				continue;
			}
			if (!t.startsWith("*") && !t.startsWith("#")) {
				continue;
			}
			int depth = 0;
			while (depth < t.length() && (t.charAt(depth) == '*' || t.charAt(depth) == '#')) {
				depth++;
			}
			String content = trimUnbalanced(t.substring(depth).trim());
			QuestWikiInfo.GuideStep step = new QuestWikiInfo.GuideStep();
			step.section = section;
			step.depth = depth;
			for (String params : templateBodies(content, "Chat option", "Chat options")) {
				List<String> parts = splitTopLevel(params);
				for (int i = 1; i < parts.size(); i++) {
					String part = parts.get(i).trim();
					if (part.contains("=")) {
						continue;
					}
					Matcher m = Pattern.compile("^(\\d{1,2})?\\s*(.*)$", Pattern.DOTALL).matcher(part);
					if (!m.matches()) {
						continue;
					}
					String text = clean(m.group(2)).replaceAll("^[~\u2713\u2714]\\s*", "");
					if (text.isEmpty()) {
						continue;
					}
					int pos = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
					step.chat.add(new QuestWikiInfo.ChatOption(pos, text));
					if (seen.add(QuestVarIndex.norm(text))) {
						info.chatOptions.add(text);
					}
				}
			}
			step.text = clean(content);
			if (!step.text.isEmpty() || !step.chat.isEmpty()) {
				info.guide.add(step);
			}
		}
	}

	// ── transcript ──────────────────────────────────────────────────────────

	static void parseTranscript(QuestWikiInfo info, String transcript) {
		Set<String> options = new LinkedHashSet<>();
		Set<String> optionKeys = new LinkedHashSet<>();
		Set<String> speakers = new LinkedHashSet<>();
		Set<String> startKeys = new LinkedHashSet<>();
		int startSelectDepth = -1;
		for (String raw : transcript.split("\n")) {
			String t = raw.trim();
			if (t.isEmpty()) {
				continue;
			}
			Matcher h = HEADING.matcher(t);
			if (h.matches()) {
				info.transcript.add(new QuestWikiInfo.TLine(0, "HEADING", "", clean(h.group(2))));
				startSelectDepth = -1;
				continue;
			}
			if (!t.startsWith("*") && !t.startsWith(":")) {
				continue;
			}
			int depth = 0;
			while (depth < t.length() && (t.charAt(depth) == '*' || t.charAt(depth) == ':')) {
				depth++;
			}
			String content = t.substring(depth).trim();
			String lower = content.toLowerCase(Locale.ROOT);
			QuestWikiInfo.TLine line;
			if (lower.startsWith("{{topt|") && clean(firstParam(content)).matches("(?i)(dialogue|conversation|option|chat) \\d+")) {
				// Tab labels for alternative conversations, not menu options.
				line = new QuestWikiInfo.TLine(depth, "CONDITION", "", clean(firstParam(content)));
			} else if (lower.startsWith("{{topt|")) {
				String text = clean(firstParam(content));
				line = new QuestWikiInfo.TLine(depth, "OPTION", "", text);
				if (!text.isEmpty() && optionKeys.add(QuestVarIndex.norm(text))) {
					options.add(text);
				}
				if (startSelectDepth == depth && !text.isEmpty()) {
					startKeys.add(text);
					startSelectDepth = -1;
				}
			} else if (lower.startsWith("{{tselect|")) {
				String text = clean(firstParam(content));
				line = new QuestWikiInfo.TLine(depth, "SELECT", "", text);
				startSelectDepth = text.toLowerCase(Locale.ROOT).matches(".*start.*quest.*") ? depth : -1;
			} else if (lower.startsWith("{{tcond|")) {
				line = new QuestWikiInfo.TLine(depth, "CONDITION", "", clean(firstParam(content)));
			} else if (lower.startsWith("{{tact|")) {
				line = new QuestWikiInfo.TLine(depth, "ACTION", "", clean(firstParam(content)));
			} else if (lower.startsWith("{{tbox|")) {
				line = new QuestWikiInfo.TLine(depth, "BOX", "", clean(lastPositional(content)));
			} else {
				Matcher s = SPEAKER.matcher(content);
				if (s.matches()) {
					String speaker = clean(s.group(1));
					line = new QuestWikiInfo.TLine(depth, "SPEAKER", speaker, clean(s.group(2)));
					if (!speaker.isEmpty() && !speaker.equalsIgnoreCase("Player")) {
						speakers.add(speaker);
					}
				} else {
					line = new QuestWikiInfo.TLine(depth, "TEXT", "", clean(content));
				}
			}
			if (!line.text.isEmpty() || "SPEAKER".equals(line.kind)) {
				info.transcript.add(line);
			}
		}
		info.transcriptOptions = new ArrayList<>(options);
		info.questStartOptions = new ArrayList<>(startKeys);
		info.speakers = new ArrayList<>(speakers);
	}

	// ── wikitext helpers ────────────────────────────────────────────────────

	/** Text between "==Name==" and the next level-2 heading. */
	static String sectionBody(String page, String name) {
		String[] lines = page.split("\n");
		StringBuilder sb = new StringBuilder();
		boolean in = false;
		for (String raw : lines) {
			Matcher h = HEADING.matcher(raw.trim());
			if (h.matches() && h.group(1).length() == 2) {
				if (in) {
					break;
				}
				in = h.group(2).trim().equalsIgnoreCase(name);
				continue;
			}
			if (in) {
				sb.append(raw).append('\n');
			}
		}
		return sb.toString();
	}

	/** Named and positional parameters of the first {{name|...}} template (brace-aware). */
	static Map<String, String> templateParams(String text, String name) {
		Map<String, String> out = new LinkedHashMap<>();
		List<String> bodies = templateBodies(text, name);
		if (bodies.isEmpty()) {
			return out;
		}
		List<String> parts = splitTopLevel(bodies.get(0));
		int positional = 1;
		for (int i = 1; i < parts.size(); i++) {
			String part = parts.get(i);
			int eq = topLevelEquals(part);
			if (eq > 0) {
				out.put(part.substring(0, eq).trim().toLowerCase(Locale.ROOT), part.substring(eq + 1).trim());
			} else {
				out.put(String.valueOf(positional++), part.trim());
			}
		}
		return out;
	}

	/** Full inner text ("name|a|b") of every {{name|...}} template, matching nested braces. */
	static List<String> templateBodies(String text, String... names) {
		List<String> out = new ArrayList<>();
		int i = 0;
		while (true) {
			int open = text.indexOf("{{", i);
			if (open < 0) {
				break;
			}
			int close = matchBraces(text, open);
			if (close < 0) {
				break;
			}
			String inner = text.substring(open + 2, close);
			String head = inner.split("[|\n]", 2)[0].trim();
			boolean wanted = false;
			for (String n : names) {
				if (head.equalsIgnoreCase(n)) {
					wanted = true;
					break;
				}
			}
			if (wanted) {
				out.add(inner);
				i = close + 2;
			} else {
				i = open + 2;
			}
		}
		return out;
	}

	private static int matchBraces(String text, int open) {
		int depth = 0;
		for (int i = open; i < text.length() - 1; i++) {
			if (text.charAt(i) == '{' && text.charAt(i + 1) == '{') {
				depth++;
				i++;
			} else if (text.charAt(i) == '}' && text.charAt(i + 1) == '}') {
				depth--;
				i++;
				if (depth == 0) {
					return i - 1;
				}
			}
		}
		return -1;
	}

	/** Splits on '|' that is not inside {{ }} or [[ ]]. */
	static List<String> splitTopLevel(String s) {
		List<String> out = new ArrayList<>();
		int braces = 0;
		int brackets = 0;
		int start = 0;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			char n = i + 1 < s.length() ? s.charAt(i + 1) : 0;
			if (c == '{' && n == '{') {
				braces++;
				i++;
			} else if (c == '}' && n == '}') {
				braces--;
				i++;
			} else if (c == '[' && n == '[') {
				brackets++;
				i++;
			} else if (c == ']' && n == ']') {
				brackets--;
				i++;
			} else if (c == '|' && braces == 0 && brackets == 0) {
				out.add(s.substring(start, i));
				start = i + 1;
			}
		}
		out.add(s.substring(start));
		return out;
	}

	private static int topLevelEquals(String part) {
		int braces = 0;
		int brackets = 0;
		for (int i = 0; i < part.length(); i++) {
			char c = part.charAt(i);
			if (c == '{') {
				braces++;
			} else if (c == '}') {
				braces--;
			} else if (c == '[') {
				brackets++;
			} else if (c == ']') {
				brackets--;
			} else if (c == '=' && braces == 0 && brackets == 0) {
				return i;
			} else if (c == '\n') {
				return -1;
			}
		}
		return -1;
	}

	private static String firstParam(String template) {
		List<String> bodies = templateBodies(template, template.substring(2).split("[|}]", 2)[0]);
		if (bodies.isEmpty()) {
			return "";
		}
		List<String> parts = splitTopLevel(bodies.get(0));
		for (int i = 1; i < parts.size(); i++) {
			if (topLevelEquals(parts.get(i)) < 0) {
				return parts.get(i);
			}
		}
		return "";
	}

	private static String lastPositional(String template) {
		List<String> bodies = templateBodies(template, template.substring(2).split("[|}]", 2)[0]);
		if (bodies.isEmpty()) {
			return "";
		}
		List<String> parts = splitTopLevel(bodies.get(0));
		for (int i = parts.size() - 1; i >= 1; i--) {
			if (topLevelEquals(parts.get(i)) < 0) {
				return parts.get(i);
			}
		}
		return "";
	}

	private static String trimUnbalanced(String s) {
		int opens = count(s, "{{");
		int closes = count(s, "}}");
		String out = s;
		while (closes > opens && out.endsWith("}}")) {
			out = out.substring(0, out.length() - 2).trim();
			closes--;
		}
		return out;
	}

	private static int count(String s, String token) {
		int n = 0;
		int i = 0;
		while ((i = s.indexOf(token, i)) >= 0) {
			n++;
			i += token.length();
		}
		return n;
	}

	private static List<String> lines(String value) {
		List<String> out = new ArrayList<>();
		if (value == null) {
			return out;
		}
		for (String raw : value.split("\n")) {
			String t = raw.trim();
			int stars = 0;
			while (stars < t.length() && (t.charAt(stars) == '*' || t.charAt(stars) == '#')) {
				stars++;
			}
			String c = clean(t.substring(stars));
			if (!c.isEmpty()) {
				out.add((stars > 1 ? "  \u2013 " : "") + c);
			}
		}
		return out;
	}

	/** Wikitext -> readable plain text. */
	static String clean(String wikitext) {
		if (wikitext == null || wikitext.isEmpty()) {
			return "";
		}
		String s = wikitext.replaceAll("(?s)<!--.*?-->", "")
				.replaceAll("(?is)<ref[^>]*/>", "")
				.replaceAll("(?is)<ref[^>]*>.*?</ref>", "")
				.replaceAll("(?i)<br\\s*/?>", " ")
				.replaceAll("<[^>]+>", "");
		for (int guard = 0; guard < 40; guard++) {
			Matcher m = INNER_LINK.matcher(s);
			if (!m.find()) {
				break;
			}
			StringBuffer sb = new StringBuffer();
			m.reset();
			while (m.find()) {
				m.appendReplacement(sb, Matcher.quoteReplacement(link(m.group(1))));
			}
			m.appendTail(sb);
			s = sb.toString();
		}
		for (int guard = 0; guard < 40; guard++) {
			Matcher m = INNER_TEMPLATE.matcher(s);
			if (!m.find()) {
				break;
			}
			StringBuffer sb = new StringBuffer();
			m.reset();
			while (m.find()) {
				m.appendReplacement(sb, Matcher.quoteReplacement(template(m.group(1))));
			}
			m.appendTail(sb);
			s = sb.toString();
		}
		s = EXT_LINK.matcher(s).replaceAll("$1");
		s = s.replace("'''", "").replace("''", "").replace("{{", "").replace("}}", "");
		s = s.replaceAll("\\s+", " ").replaceAll("\\s+([,.;:!?)])", "$1").replaceAll("\\(\\s*\\)", "");
		// {{SCP|Crafting|8}} [[Crafting]] renders "8 Crafting Crafting": drop the doubled skill word.
		s = s.replaceAll("\\b([A-Z][a-z]+) \\1\\b", "$1");
		return s.trim();
	}

	private static String link(String inner) {
		String lower = inner.toLowerCase(Locale.ROOT).trim();
		if (lower.startsWith("file:") || lower.startsWith("image:") || lower.startsWith("category:")) {
			return "";
		}
		int bar = inner.lastIndexOf('|');
		String text = bar >= 0 ? inner.substring(bar + 1) : inner;
		int hash = text.indexOf('#');
		if (bar < 0 && hash >= 0) {
			text = text.substring(0, hash);
		}
		return text.trim();
	}

	private static String template(String inner) {
		List<String> parts = splitTopLevel(inner);
		String name = parts.get(0).trim().toLowerCase(Locale.ROOT);
		List<String> pos = new ArrayList<>();
		Map<String, String> named = new LinkedHashMap<>();
		for (int i = 1; i < parts.size(); i++) {
			String p = parts.get(i);
			int eq = p.indexOf('=');
			if (eq > 0 && !p.substring(0, eq).contains(" ")) {
				named.put(p.substring(0, eq).trim().toLowerCase(Locale.ROOT), p.substring(eq + 1).trim());
			} else {
				pos.add(p.trim());
			}
		}
		switch (name) {
			case "floornumber": {
				String uk = named.getOrDefault("uk", pos.isEmpty() ? "" : pos.get(0));
				try {
					int n = Integer.parseInt(uk.trim());
					return n == 0 ? "ground floor" : n + ordinal(n) + " floor";
				} catch (NumberFormatException e) {
					return "floor";
				}
			}
			case "chat option":
			case "chat options": {
				List<String> opts = new ArrayList<>();
				for (String p : pos) {
					String t = p.replaceFirst("^\\d{1,2}", "").trim();
					if (!t.isEmpty()) {
						opts.add(t);
					}
				}
				return opts.isEmpty() ? "" : "(chat: " + String.join(" \u2022 ", opts) + ")";
			}
			case "coins":
			case "nocoins":
				// {{Coins|{{GEP|x}} + {{GEP|y}}}}: live prices are blank offline, so only "coins" is left.
				return pos.isEmpty() || pos.get(0).replaceAll("[+\\s]", "").isEmpty() ? "coins" : pos.get(0) + " coins";
			case "scp":
			case "skill clickpic":
				if (pos.size() >= 2) {
					return pos.get(1) + " " + pos.get(0);
				}
				return pos.isEmpty() ? "" : pos.get(0);
			case "plink":
			case "plinkp":
			case "plinkt":
			case "plinkq":
			case "fairycode":
			case "keypress":
			case "nowrap":
			case "nw":
			case "colour":
			case "color":
			case "kbd":
				return pos.isEmpty() ? "" : pos.get(pos.size() - 1);
			case "boostable":
			case "ironman":
			case "efn":
			case "gep":
			case "ge price":
			case "map":
			case "checklist":
			default:
				return "";
		}
	}

	private static String ordinal(int n) {
		int mod100 = n % 100;
		if (mod100 >= 11 && mod100 <= 13) {
			return "th";
		}
		switch (n % 10) {
			case 1:
				return "st";
			case 2:
				return "nd";
			case 3:
				return "rd";
			default:
				return "th";
		}
	}
}
