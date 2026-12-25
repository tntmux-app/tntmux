import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.ILine;
import org.jacoco.core.analysis.IMethodCoverage;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.tools.ExecFileLoader;

/**
 * CoverageMap DIR CLASSES TEST_CLASSES: reads each task's index.tsv (number, test class, test,
 * milliseconds, result) and NUMBER.exec files under DIR/probes, and writes
 * DIR/map.tsv: per test and per test class, its seconds and the app lines and branches (of the
 * classes in CLASSES) that it alone covered, with the first few such lines. Read by coverage-map.sh.
 *
 * It also prints how many dumps ran part of another test's own method (from TEST_CLASSES): the
 * dump arrived after the next test began, so that test's first steps count for the one before it.
 * That is a lower bound: set-up outside test methods, and tests whose only probes come late, leak
 * unseen. Code that runs once per JVM counts for whichever test ran it first.
 */
public final class CoverageMap {
    record Test(String testClass, String name, long millis, String result, Map<Long, boolean[]> probes) {}

    /** A group of tests: its seconds and count, the probes they hit, and what only they covered. */
    static final class Group {
        final String name;
        long millis;
        int tests;
        int lines;
        int branches;
        final List<String> examples = new ArrayList<>();
        final Map<Long, boolean[]> probes = new HashMap<>();

        Group(String name) {
            this.name = name;
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        File classes = new File(args[1]);
        File testClasses = new File(args[2]);
        Map<Long, String> names = new HashMap<>();
        List<Test> tests = readTests(dir.resolve("probes"), names);
        StringBuilder out = new StringBuilder("kind\tname\ttests\tseconds\tunique_lines\tunique_branches\tresult\texamples\n");
        List<String> each = new ArrayList<>();
        for (int index = 0; index < tests.size(); index++) each.add(String.valueOf(index));
        for (Group group : unique(tests, each, names, classes)) {
            Test test = tests.get(Integer.parseInt(group.name));
            out.append(row("test", test.testClass() + "#" + test.name(), group, test.result()));
        }
        for (Group group : unique(tests, tests.stream().map(Test::testClass).toList(), names, classes)) {
            out.append(row("class", group.name, group, ""));
        }
        Files.writeString(dir.resolve("map.tsv"), out);
        System.out.println("coverage-map: at least " + late(tests, names, testClasses) + " of " + tests.size()
            + " dumps also ran part of the next test (per-test figures are indicative)");
    }

    static List<Test> readTests(Path probes, Map<Long, String> names) throws IOException {
        List<Test> tests = new ArrayList<>();
        try (var files = Files.walk(probes)) {
            for (Path index : files.filter(file -> file.getFileName().toString().equals("index.tsv")).sorted().toList()) {
                for (String row : Files.readAllLines(index)) {
                    String[] field = row.split("\t");
                    ExecFileLoader loader = new ExecFileLoader();
                    loader.load(index.resolveSibling(field[0] + ".exec").toFile());
                    Map<Long, boolean[]> hit = new HashMap<>();
                    for (ExecutionData data : loader.getExecutionDataStore().getContents()) {
                        if (data.hasHits()) {
                            hit.put(data.getId(), data.getProbes());
                            names.put(data.getId(), data.getName());
                        }
                    }
                    tests.add(new Test(field[1], field[2], Long.parseLong(field[3]), field[4], hit));
                }
            }
        }
        return tests;
    }

    /** How many tests' dumps covered part of another test's own method body. */
    static int late(List<Test> tests, Map<Long, String> names, File testClasses) throws IOException {
        Map<String, List<String>> methods = new HashMap<>();
        for (Test test : tests) methods.computeIfAbsent(test.testClass().replace('.', '/'), unused -> new ArrayList<>()).add(test.name());
        int late = 0;
        for (Test test : tests) {
            boolean other = false;
            for (Map.Entry<Long, boolean[]> entry : test.probes().entrySet()) {
                String name = names.get(entry.getKey());
                File file = new File(testClasses, name + ".class");
                if (!methods.containsKey(name) || !file.isFile()) continue;
                IClassCoverage coverage = analyze(entry.getKey(), name, entry.getValue(), Files.readAllBytes(file.toPath()));
                if (coverage == null) continue;
                for (IMethodCoverage method : coverage.getMethods()) {
                    boolean own = name.equals(test.testClass().replace('.', '/')) && method.getName().equals(test.name());
                    if (!own && method.getInstructionCounter().getCoveredCount() > 0 && methods.get(name).contains(method.getName())) other = true;
                }
            }
            if (other) late++;
        }
        return late;
    }

    static String row(String kind, String name, Group group, String result) {
        return kind + "\t" + name + "\t" + group.tests + "\t" + String.format("%.1f", group.millis / 1000.0) + "\t"
            + group.lines + "\t" + group.branches + "\t" + result + "\t" + String.join(" ", group.examples) + "\n";
    }

    /** Groups the tests by their keys and finds each group's lines and branches that no other group covered. */
    static List<Group> unique(List<Test> tests, List<String> keys, Map<Long, String> names, File classes)
        throws IOException {
        Map<String, Group> groups = new LinkedHashMap<>();
        for (int index = 0; index < tests.size(); index++) {
            Test test = tests.get(index);
            Group group = groups.computeIfAbsent(keys.get(index), Group::new);
            group.millis += test.millis();
            group.tests++;
            test.probes().forEach((id, hit) -> {
                boolean[] union = group.probes.computeIfAbsent(id, unused -> new boolean[hit.length]);
                for (int probe = 0; probe < hit.length; probe++) union[probe] |= hit[probe];
            });
        }
        // How many groups hit each probe, and the last that did: its owner, when only one did.
        Map<Long, int[]> count = new HashMap<>();
        Map<Long, Group[]> owner = new HashMap<>();
        for (Group group : groups.values()) {
            group.probes.forEach((id, hit) -> {
                int[] counts = count.computeIfAbsent(id, unused -> new int[hit.length]);
                Group[] owners = owner.computeIfAbsent(id, unused -> new Group[hit.length]);
                for (int probe = 0; probe < hit.length; probe++) {
                    if (hit[probe]) {
                        counts[probe]++;
                        owners[probe] = group;
                    }
                }
            });
        }
        for (Map.Entry<Long, int[]> entry : count.entrySet()) {
            long id = entry.getKey();
            String name = names.get(id);
            File file = new File(classes, name + ".class");
            if (!file.isFile()) continue; // a test or library class: only app code counts
            int[] counts = entry.getValue();
            boolean[] all = new boolean[counts.length];
            Map<Group, boolean[]> only = new LinkedHashMap<>();
            for (int probe = 0; probe < counts.length; probe++) {
                all[probe] = counts[probe] > 0;
                if (counts[probe] == 1) {
                    only.computeIfAbsent(owner.get(id)[probe], unused -> new boolean[counts.length])[probe] = true;
                }
            }
            if (only.isEmpty()) continue;
            byte[] bytes = Files.readAllBytes(file.toPath());
            IClassCoverage everyone = analyze(id, name, all, bytes);
            if (everyone == null) continue;
            for (Map.Entry<Group, boolean[]> mine : only.entrySet()) {
                boolean[] rest = all.clone();
                boolean[] alone = mine.getValue();
                for (int probe = 0; probe < rest.length; probe++) rest[probe] &= !alone[probe];
                IClassCoverage others = analyze(id, name, rest, bytes);
                Group group = mine.getKey();
                for (int number = everyone.getFirstLine(); number >= 0 && number <= everyone.getLastLine(); number++) {
                    ILine with = everyone.getLine(number);
                    ILine without = others.getLine(number);
                    if (with.getInstructionCounter().getCoveredCount() > 0 && without.getInstructionCounter().getCoveredCount() == 0) {
                        group.lines++;
                        if (group.examples.size() < 5) {
                            group.examples.add(everyone.getPackageName() + "/" + everyone.getSourceFileName() + ":" + number);
                        }
                    }
                    group.branches += with.getBranchCounter().getCoveredCount() - without.getBranchCounter().getCoveredCount();
                }
            }
        }
        return new ArrayList<>(groups.values());
    }

    /** One class's coverage, with these probes hit; null when it is not one JaCoCo reports. */
    static IClassCoverage analyze(long id, String name, boolean[] probes, byte[] bytes) throws IOException {
        ExecutionDataStore store = new ExecutionDataStore();
        store.put(new ExecutionData(id, name, probes));
        IClassCoverage[] result = new IClassCoverage[1];
        new Analyzer(store, coverage -> result[0] = coverage).analyzeClass(bytes, name);
        return result[0];
    }
}
