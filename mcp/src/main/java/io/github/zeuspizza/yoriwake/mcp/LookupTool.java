package io.github.zeuspizza.yoriwake.mcp;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** {@code yoriwake_tests_for}: {@link Lookup} as a tool. Read-only, since it starts nothing and writes nothing. */
final class LookupTool {

    private LookupTool() {
    }

    private static final List<String> ARGUMENTS = Arrays.asList("classes", "files", "test", "limit");

    static Map<String, Object> definition() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("classes", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "string"),
                "description", "Classes to find the tests of: a full name, or the end of one (Foo, Outer.Inner)."));
        properties.put("files", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "string"),
                "description", "Source files to find the tests of, each read as the class its path names."));
        properties.put("test", BuildQuery.map("type", "string",
                "description", "A test class, or one of its methods (FooTest.adds), to list the classes it ran."));
        properties.put("limit", BuildQuery.map("type", "integer", "minimum", 1L,
                "description", "At most this many test classes per class or file (default " + Lookup.DEFAULT_LIMIT
                        + "), or classes of a test (default " + Lookup.DEFAULT_CLASSES + ")."));
        return BuildQuery.map(
                "name", ServeEntry.LOOKUP_TOOL,
                "title", "Which recorded tests ran this class?",
                "description", DESCRIPTION,
                "inputSchema", BuildQuery.map("type", "object", "properties", properties, "additionalProperties", false),
                "outputSchema", BuildQuery.map("type", "object",
                        "properties", BuildQuery.map(
                                "build", BuildQuery.map("type", "string"),
                                "maps", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "object")),
                                "notRead", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "object")),
                                "answers", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "object")),
                                "error", BuildQuery.map("type", "string"),
                                "note", BuildQuery.map("type", "string")),
                        "required", List.of("note")),
                "annotations", BuildQuery.map("readOnlyHint", true, "destructiveHint", false,
                        "idempotentHint", true, "openWorldHint", false));
    }

    /** Answers {@code arguments} from the maps of {@code build}; what no map can answer is a tool error. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> call(BuildQuery build, Object arguments) {
        if (!(arguments instanceof Map)) {
            return SelectTestsTool.toolError("arguments must be an object", null);
        }
        Map<String, Object> args = (Map<String, Object>) arguments;
        for (String name : args.keySet()) {
            if (!ARGUMENTS.contains(name)) {
                return SelectTestsTool.toolError("unknown argument '" + name + "'; the build is fixed when the server starts", null);
            }
        }
        Lookup.Request request;
        try {
            request = new Lookup.Request(SelectTestsTool.strings(args, "classes"), SelectTestsTool.strings(args, "files"),
                    SelectTestsTool.string(args, "test", false), SelectTestsTool.limit(args.get("limit"), null));
        } catch (IllegalArgumentException invalid) {
            return SelectTestsTool.toolError(invalid.getMessage(), null);
        }
        if (request.classes.isEmpty() && request.files.isEmpty() && request.test == null) {
            return SelectTestsTool.toolError("name what to look up: 'classes', 'files' or 'test'", null);
        }
        if (build == null) {
            return SelectTestsTool.toolError("the server found no Gradle or Maven build where it started; start it in the project", null);
        }
        Lookup.Answer answer = Lookup.answer(build, request);
        return BuildQuery.map(
                "content", List.of(BuildQuery.map("type", "text", "text", answer.text)),
                "structuredContent", answer.structured,
                "isError", answer.failed);
    }

    private static final String DESCRIPTION =
            "Which recorded tests ran a class, the one that touches fewest other classes first, so you know which to "
                    + "read before you edit it; or which classes a test ran. Reads the map the last recording left "
                    + "and starts no build, so it answers at once, also while a build runs. For finding and reading "
                    + "tests only: a test can depend on a class it never executes, and an answer without tests says "
                    + "why. Which tests a change needs is yoriwake_select_tests.";
}
