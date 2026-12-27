package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

/** {@code lookup}: the answer of {@link Lookup} on the command line. Exits 1 when no map could be read. */
final class LookupEntry implements Entry {

    @Override
    public String name() {
        return "lookup";
    }

    @Override
    public String summary() {
        return "Prints which recorded tests ran a class, or what a test ran "
                + "[--class <name>] [--file <path>] [--test <test>] [--limit <n>] [--json] [--project <dir>].";
    }

    @Override
    public int run(String[] args, PrintStream out, PrintStream err) {
        File start = new File(".");
        List<String> classes = new ArrayList<>();
        List<String> files = new ArrayList<>();
        String test = null;
        Integer limit = null;
        boolean json = false;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--json")) {
                json = true;
                continue;
            }
            int equals = args[i].indexOf('=');
            String option = equals < 0 ? args[i] : args[i].substring(0, equals);
            if (!List.of("--class", "--file", "--test", "--limit", "--project").contains(option)) {
                err.println("Unknown argument: " + args[i]);
                return 2;
            }
            String value = equals >= 0 ? args[i].substring(equals + 1) : i + 1 < args.length ? args[++i] : "";
            if (value.isEmpty()) {
                err.println(option + " needs a value");
                return 2;
            }
            switch (option) {
                case "--class": classes.add(value); break;
                case "--file": files.add(value); break;
                case "--test": test = value; break;
                case "--project": start = new File(value); break;
                default:
                    if (!value.matches("[1-9][0-9]{0,8}")) {
                        err.println("--limit must be a positive integer, not " + value);
                        return 2;
                    }
                    limit = Integer.valueOf(value);
            }
        }
        if (classes.isEmpty() && files.isEmpty() && test == null) {
            err.println("Name what to look up: --class, --file or --test");
            return 2;
        }
        BuildQuery build = BuildQuery.find(start, 0, err);
        if (build == null) {
            err.println("[yoriwake] no Gradle or Maven build at or above " + start.getAbsolutePath());
            return 1;
        }
        Lookup.Answer answer = Lookup.answer(build, new Lookup.Request(classes, files, test, limit));
        if (json) {
            out.println(Json.write(answer.structured));
        } else {
            (answer.failed ? err : out).print(answer.text);
        }
        return answer.failed ? 1 : 0;
    }
}
