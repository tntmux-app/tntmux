import java.io.File;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.analysis.ILine;
import org.jacoco.core.analysis.ISourceFileCoverage;
import org.jacoco.core.tools.ExecFileLoader;

/**
 * `LineCoverage EXEC CLASSES` (or `EXEC... -- CLASSES...`): every source line with code, as
 * `package/File.kt TAB line TAB status TAB missed branches TAB branches`, the status being `NOT_COVERED`,
 * `PARTLY_COVERED`, or `FULLY_COVERED`. Read by `changed-coverage.py` and `scripts/android/termlib-coverage.sh`.
 */
public final class LineCoverage {
    public static void main(String[] args) throws Exception {
        ExecFileLoader loader = new ExecFileLoader();
        int firstClass = 1;
        loader.load(new File(args[0]));
        if (args.length > 2) {
            for (; !args[firstClass].equals("--"); firstClass++) {
                loader.load(new File(args[firstClass]));
            }
            firstClass++;
        }
        CoverageBuilder builder = new CoverageBuilder();
        Analyzer analyzer = new Analyzer(loader.getExecutionDataStore(), builder);
        for (int index = firstClass; index < args.length; index++) {
            analyzer.analyzeAll(new File(args[index]));
        }
        StringBuilder out = new StringBuilder();
        for (ISourceFileCoverage file : builder.getSourceFiles()) {
            String path = file.getPackageName() + "/" + file.getName();
            for (int number = file.getFirstLine(); number >= 0 && number <= file.getLastLine(); number++) {
                ILine line = file.getLine(number);
                String status = switch (line.getStatus()) {
                    case ICounter.NOT_COVERED -> "NOT_COVERED";
                    case ICounter.PARTLY_COVERED -> "PARTLY_COVERED";
                    case ICounter.FULLY_COVERED -> "FULLY_COVERED";
                    default -> null;
                };
                if (status == null) continue;
                ICounter branches = line.getBranchCounter();
                out.append(path).append('\t').append(number).append('\t').append(status).append('\t')
                    .append(branches.getMissedCount()).append('\t').append(branches.getTotalCount()).append('\n');
            }
        }
        System.out.print(out);
    }
}
