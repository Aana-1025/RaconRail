package dev.reconrail.cases;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import tools.jackson.core.*;
import tools.jackson.core.json.JsonFactory;

/** Strict command JSON: duplicate/unknown fields and invalid Unicode are rejected. */
final class CaseJson {
    private static final int MAX_COMMAND_BYTES = 64 * 1024;
    private static final JsonFactory JSON = JsonFactory.builder().streamReadConstraints(
        StreamReadConstraints.builder().maxNestingDepth(8).maxStringLength(65536)
            .maxNameLength(64).maxNumberLength(32).build()).build();

    record Create(String title, Map<String,Object> purposeContext,
                  Map<String,Object> providerNamespace, Map<String,Object> appNamespace) {}
    record Patch(boolean hasTitle, String title, Map<String,Object> purposeContext, String state) {}

    private CaseJson() {}

    static Create create(byte[] bytes) {
        Map<String,Object> root = object(parse(bytes));
        fields(root, Set.of("title", "purposeContext", "providerNamespace", "appNamespace"));
        if (!root.containsKey("purposeContext") || !root.containsKey("providerNamespace") || !root.containsKey("appNamespace")) throw CaseProblem.invalid();
        String title = root.containsKey("title") ? text(root.get("title"), 1024, true) : null;

        Map<String,Object> purpose = purposeContext(root.get("purposeContext"));

        Map<String,Object> provider = object(root.get("providerNamespace"));
        fields(provider, Set.of("provider", "accountId", "sandboxId", "livemode"));
        if (!provider.keySet().equals(Set.of("provider", "accountId", "sandboxId", "livemode"))
                || !"stripe".equals(provider.get("provider")) || !Boolean.FALSE.equals(provider.get("livemode"))) throw CaseProblem.invalid();
        text(provider.get("accountId"), 255, false); text(provider.get("sandboxId"), 255, false);

        Map<String,Object> app = object(root.get("appNamespace"));
        fields(app, Set.of("systemId", "environmentId"));
        if (!app.keySet().equals(Set.of("systemId", "environmentId"))) throw CaseProblem.invalid();
        text(app.get("systemId"), 255, false); text(app.get("environmentId"), 255, false);
        return new Create(title, purpose, provider, app);
    }

    static Patch patch(byte[] bytes) {
        Map<String,Object> root = object(parse(bytes));
        fields(root, Set.of("title", "purposeContext", "state"));
        if (root.isEmpty()) throw CaseProblem.invalid();
        Object title = root.get("title");
        String state = root.containsKey("state") ? text(root.get("state"), 8, false) : null;
        if (state != null && !"ACTIVE".equals(state) && !"ARCHIVED".equals(state)) throw CaseProblem.invalid();
        return new Patch(root.containsKey("title"), title == null ? null : text(title, 1024, true),
            root.containsKey("purposeContext") ? purposeContext(root.get("purposeContext")) : null, state);
    }

    private static Map<String,Object> purposeContext(Object value) {
        Map<String,Object> purpose = object(value);
        fields(purpose, Set.of("purpose"));
        if (purpose.containsKey("purpose")) text(purpose.get("purpose"), 1024, true);
        return purpose;
    }

    static Map<String,Object> databaseObject(String json) {
        return object(parse(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static Object parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_COMMAND_BYTES) throw CaseProblem.malformed();
        try {
            String value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (value.isEmpty() || value.charAt(0) == '\ufeff') throw CaseProblem.malformed();
            try (JsonParser parser = JSON.createParser(value)) {
                if (parser.nextToken() == null) throw CaseProblem.malformed();
                Object result = read(parser, 0);
                if (parser.nextToken() != null) throw CaseProblem.malformed();
                return result;
            }
        } catch (CharacterCodingException | JacksonException error) {
            throw CaseProblem.malformed();
        } catch (IOException error) {
            throw CaseProblem.malformed();
        }
    }

    private static Object read(JsonParser parser, int depth) throws IOException {
        if (depth > 8) throw CaseProblem.invalid();
        return switch (parser.currentToken()) {
            case START_OBJECT -> {
                Map<String,Object> map = new LinkedHashMap<>();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.PROPERTY_NAME) throw CaseProblem.malformed();
                    String name = valid(parser.currentName());
                    if (map.containsKey(name)) throw CaseProblem.malformed();
                    if (parser.nextToken() == null) throw CaseProblem.malformed();
                    map.put(name, read(parser, depth + 1));
                }
                yield Collections.unmodifiableMap(map);
            }
            case VALUE_STRING -> valid(parser.getString());
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            default -> throw CaseProblem.invalid();
        };
    }

    private static String valid(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == 0 || Character.isLowSurrogate(c)) throw CaseProblem.invalid();
            if (Character.isHighSurrogate(c) && (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i)))) throw CaseProblem.invalid();
        }
        return value;
    }

    private static String text(Object value, int maxBytes, boolean empty) {
        if (!(value instanceof String string)) throw CaseProblem.invalid();
        int length = string.getBytes(StandardCharsets.UTF_8).length;
        if ((!empty && length == 0) || length > maxBytes) throw CaseProblem.invalid();
        return string;
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> object(Object value) {
        if (!(value instanceof Map<?,?>)) throw CaseProblem.invalid();
        return (Map<String,Object>) value;
    }

    private static void fields(Map<String,Object> value, Set<String> allowed) {
        if (!allowed.containsAll(value.keySet())) throw CaseProblem.invalid();
    }

    static String canonicalJson(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean bool) return bool.toString();
        if (value instanceof String string) {
            StringBuilder out = new StringBuilder("\"");
            for (int i = 0; i < string.length(); i++) {
                char c = string.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\b' -> out.append("\\b");
                    case '\f' -> out.append("\\f");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> { if (c < 32) out.append(String.format(Locale.ROOT, "\\u%04x", (int)c)); else out.append(c); }
                }
            }
            return out.append('"').toString();
        }
        if (value instanceof Map<?,?> raw) {
            @SuppressWarnings("unchecked") Map<String,Object> map = (Map<String,Object>) raw;
            List<String> keys = new ArrayList<>(map.keySet());
            keys.sort((a,b) -> Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)));
            List<String> entries = new ArrayList<>();
            for (String key : keys) entries.add(canonicalJson(key) + ":" + canonicalJson(map.get(key)));
            return "{" + String.join(",", entries) + "}";
        }
        throw CaseProblem.invalid();
    }
}
