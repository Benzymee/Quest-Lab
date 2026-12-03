package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonSerializer;
import java.util.Collection;
import java.util.Map;

/**
 * Gson on Java 17 cannot serialize {@code Collections.emptyList()} / {@code emptyMap()}: it reflects on their private
 * constructors and throws InaccessibleObjectException. These serializers write every collection and map straight from
 * its contents so no JVM --add-opens flag is needed. Reading is untouched and still uses Gson's own adapters.
 */
final class QuestLabGson {
	private QuestLabGson() {
	}

	static GsonBuilder configure(GsonBuilder builder) {
		return builder
				.registerTypeHierarchyAdapter(Collection.class, (JsonSerializer<Collection<?>>) (src, type, ctx) -> {
					JsonArray array = new JsonArray();
					for (Object element : src) {
						array.add(ctx.serialize(element));
					}
					return array;
				})
				.registerTypeHierarchyAdapter(Map.class, (JsonSerializer<Map<?, ?>>) (src, type, ctx) -> {
					JsonObject object = new JsonObject();
					for (Map.Entry<?, ?> entry : src.entrySet()) {
						object.add(String.valueOf(entry.getKey()), ctx.serialize(entry.getValue()));
					}
					return object;
				});
	}

	static Gson create(Gson base) {
		return configure(base.newBuilder().disableHtmlEscaping()).create();
	}
}
