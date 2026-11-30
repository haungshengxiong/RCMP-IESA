package maxp;

import maxp.algorithm.MaxPPureAlgorithm;

import java.math.BigDecimal;
import java.nio.file.Path;

/** Entry point for the pure Java Max-P solver. */
public final class Main {

    // 1 maximizes CMI and 2 minimizes heterogeneity.
    private static final int[] OBJECTIVE_MODES = {1, 2};

    // CDT OR ROOK
    public static boolean USE_CDT = false;

    // Input Shapefile path.
    private String shpPath = "data/70k/70k.shp";

    private String heterogeneityField = "households";

    private String thresholdField = "pop2015";
    private double threshold = 50000.0;

    // Number of region-growing iterations.
    private static final int CONSTRUCTION_ITERATIONS = 500;

    // Maximum number of threads for component geometry preprocessing and component solving.
    private static final int PARALLELISM = 8;

    // Evaluation budget is ceil(1000 * 1.27^r); also configures the tabu-list length.
    private static final int BUDGET_EXPONENT_R = 35;
    private static final int TABU_LENGTH = 0;

    private static final boolean OUTPUT_PARTITION_CSV = false;

    public static void main(String[] args) throws Exception {
        /* Configure dataset and run settings. */
        Main configuration = new Main();
        MaxPPureAlgorithm.RunSettings settings = configuration.runSettings(OUTPUT_PARTITION_CSV);
        /* Simulated annealing. */
        MaxPPureAlgorithm.Result result = new MaxPPureAlgorithm().solveForSa(settings);
        /* Tabu search. */
       // MaxPPureAlgorithm.Result result = new MaxPPureAlgorithm().solveForTs(settings);

        System.out.println("Region count: " + result.regionCount());
        System.out.println("constructionSeconds: " + decimal(result.constructionSeconds()));
        System.out.println("localSearchSeconds: " + decimal(result.localSearchSeconds()));
        System.out.println("beforeOptimization: " + decimal(result.beforeOptimization()));
        System.out.println("afterOptimization: " + decimal(result.afterOptimization()));
        if (result.labelsCsv() == null) {
            System.out.println("Labels CSV: disabled");
        } else {
            System.out.println("Labels CSV: " + result.labelsCsv());
            System.out.println("Component summary CSV: " + result.labelsCsv().resolveSibling(
                    result.labelsCsv().getFileName().toString().replace("_labels.csv", "_components.csv")));
        }
    }

    public Main() {
    }

    public Main(String shpPath, String thresholdField, String heterogeneityField, double threshold) {
        this.shpPath = shpPath;
        this.thresholdField = thresholdField;
        this.heterogeneityField = heterogeneityField;
        this.threshold = threshold;
    }

    public static int[] objectiveModes() {
        return OBJECTIVE_MODES.clone();
    }

    public static int parallelism() {
        return PARALLELISM;
    }

    public MaxPPureAlgorithm.RunSettings runSettings(boolean outputPartitionCsv) {
        return  new MaxPPureAlgorithm.RunSettings(
                new MaxPPureAlgorithm.DatasetSettings(
                        Path.of(shpPath), heterogeneityField, thresholdField, threshold),
                new MaxPPureAlgorithm.SearchSettings(
                        CONSTRUCTION_ITERATIONS, BUDGET_EXPONENT_R, TABU_LENGTH, PARALLELISM),
                outputPartitionCsv);
    }

    // Formats a numeric result without scientific notation.
    private static String decimal(double value) {
        return BigDecimal.valueOf(value).toPlainString();
    }
}
