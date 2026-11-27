package maxp.algorithm;

import lombok.Data;
import maxp.Main;
import maxp.model.Component;
import maxp.model.Region;
import maxp.datastructure.IndexedIntSet;
import maxp.datastructure.IndexedMinHeap;
import maxp.utils.ShapefileLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Entry point and phase coordinator for the Max-P solver. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
@Data
public final class MaxPPureAlgorithm {
    private final Random random;
    private final int[] objectiveModes = Main.objectiveModes();
    private final RegionGrowing regionGrowing;
    private final EnclaveAssignment enclaveAssignment;
    private final LocalSearch localSearch;
    static final Comparator<Move> MOVE_ORDER = Comparator.comparingDouble(Move::deltaObjective)
                    .thenComparingInt(Move::parcelId).thenComparingInt(Move::fromRegion).thenComparingInt(Move::toRegion);

    // Creates a solver with a new random source.
    public MaxPPureAlgorithm() {
        this(new Random());
    }

    // Creates a solver using the supplied random source.
    public MaxPPureAlgorithm(Random random) {
        this.random = random;
        regionGrowing = new RegionGrowing(random, objectiveModes[0]);
        enclaveAssignment = new EnclaveAssignment(random, objectiveModes[1]);
        localSearch = new LocalSearch(random, objectiveModes[1]);
    }

    // Runs the solver with simulated annealing as the local search method.
    public Result solveForSa(RunSettings settings) throws Exception {
        return solve(settings, false);
    }

    // Runs the solver with tabu search as the local search method.
    public Result solveForTs(RunSettings settings) throws Exception {
        return solve(settings, true);
    }

    // Validates input, solves eligible components, and writes result files.
    private Result solve(RunSettings settings, boolean tabuSearch) throws Exception {
        DatasetSettings dataset = settings.dataset();
        SearchSettings search = settings.search();
        ComponentValidation componentValidation = validateAndLoadComponents(settings);
        ShapefileLoader.LoadedData data = componentValidation.data();
        List<Component> allComponents = componentValidation.allComponents();
        List<Component> validComponents = componentValidation.validComponents();

        long evaluationBudget = evaluationBudget(search.budgetExponentR());
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(search.parallelism(), validComponents.size()));
        List<Future<ComponentOutcome>> futures = new ArrayList<>(validComponents.size());
        try {
            for (Component component : validComponents) {
                long componentSeed = random.nextLong();
                futures.add(executor.submit(() -> new MaxPPureAlgorithm(new Random(componentSeed))
                        .solveComponent(component, data.subset(component.parcelIds()), settings, evaluationBudget, tabuSearch)));
            }
            List<ComponentOutcome> outcomes = new ArrayList<>(futures.size());
            for (Future<ComponentOutcome> future : futures) outcomes.add(future.get());

            int regionCount = 0;
            double beforeOptimization = 0.0;
            double afterOptimization = 0.0;
            double constructionSeconds = 0.0;
            double localSearchSeconds = 0.0;
            for (ComponentOutcome outcome : outcomes) {
                regionCount += outcome.after().regions.size();
                beforeOptimization += totalOptimizationMetric(outcome.before());
                afterOptimization += totalOptimizationMetric(outcome.after());
                constructionSeconds += outcome.timing().constructionSeconds();
                localSearchSeconds += outcome.timing().localSearchSeconds();
            }
            Path labelsCsv = writeLabelsCsv(dataset.shapefile(), data, outcomes);
            writeComponentSummaryCsv(dataset.shapefile(), allComponents, outcomes);
            return new Result(regionCount, beforeOptimization, afterOptimization,
                    constructionSeconds, localSearchSeconds, labelsCsv);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Parallel component processing was interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Parallel component processing failed", e.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    // Validates solver settings and loads connected components from the dataset.
    private ComponentValidation validateAndLoadComponents(RunSettings settings) throws Exception {
        DatasetSettings dataset = settings.dataset();
        SearchSettings search = settings.search();
        if (search.constructionIterations() <= 0) throw new IllegalArgumentException("Construction iterations must be greater than 0");
        if (search.budgetExponentR() < 0) throw new IllegalArgumentException("Budget exponent r must be non-negative");
        if (search.tabuLength() < 0) throw new IllegalArgumentException("Tabu list length must be non-negative");
        if (search.parallelism() <= 0) throw new IllegalArgumentException("Parallelism must be greater than 0");
        if (!Double.isFinite(dataset.threshold())) throw new IllegalArgumentException("Threshold must be finite");
        if (objectiveModes.length != 2 || Arrays.stream(objectiveModes).anyMatch(mode -> mode != 1 && mode != 2)) {
            throw new IllegalArgumentException("objective-mode must contain exactly two values, each of which must be 1 or 2");
        }

        ShapefileLoader loader = new ShapefileLoader();
        ShapefileLoader.LoadedData data = loader.loadForComponents(dataset.shapefile(), dataset.heterogeneityField(), dataset.thresholdField());
        List<Component> allComponents = Component.buildAllComponents(data.parcels());
        List<Component> validComponents = allComponents.stream()
                .filter(component -> component.thresholdSum() >= dataset.threshold()).toList();
        if (validComponents.isEmpty()) throw new IllegalArgumentException("No connected component meets the minimum threshold");
        return new ComponentValidation(data, allComponents, validComponents);
    }

    // Constructs and locally improves candidate partitions for one component.
    private ComponentOutcome solveComponent(Component component, ShapefileLoader.LoadedData data,
                                            RunSettings settings, long evaluationBudget,
                                            boolean tabuSearch) {
        long constructionStart = System.nanoTime();
        DatasetSettings dataset = settings.dataset();
        SearchSettings search = settings.search();
        List<State> candidates = regionGrowing.construct(
                data, dataset.threshold(), search.constructionIterations(), enclaveAssignment::assign);
        double constructionSeconds = (System.nanoTime() - constructionStart) / 1_000_000_000.0;
        if (candidates.isEmpty()) throw new IllegalStateException("No feasible initial solution was generated for component: " + component.componentId());

        long searchStart = System.nanoTime();
        State best = null;
        State bestBeforeSearch = null;
        double bestObjective = Double.POSITIVE_INFINITY;
        for (State candidate : candidates) {
            State searched;
            if (tabuSearch) {
                searched = localSearch.runTs(candidate, dataset.threshold(), evaluationBudget, search.tabuLength());
            } else {
                double temperature = localSearch.determineInitialTemperature(
                        candidate, dataset.threshold(), evaluationBudget, search.tabuLength());
                searched = localSearch.runSa(
                        candidate, dataset.threshold(), evaluationBudget, search.tabuLength(), temperature);
            }
            double objective = objectiveCost(searched);
            if (best == null || objective < bestObjective) {
                best = searched;
                bestBeforeSearch = candidate.copy();
                bestObjective = objective;
            }
        }
        double localSearchSeconds = (System.nanoTime() - searchStart) / 1_000_000_000.0;
        return new ComponentOutcome(component, data, bestBeforeSearch, best, new ComponentTiming(constructionSeconds, localSearchSeconds));
    }

    // Sums the selected optimization metric across all regions.
    private double totalOptimizationMetric(State state) {
        return objectiveModes[1] == 1
                ? state.regions.values().stream().mapToDouble(Region::cmi).sum()
                : state.regions.values().stream().mapToDouble(Region::heterogeneity).sum();
    }

    // Converts the selected metric into a minimization cost.
    private double objectiveCost(State state) {
        double metric = totalOptimizationMetric(state);
        return objectiveModes[1] == 1 ? -metric : metric;
    }

    // Converts the budget exponent into a bounded evaluation count.
    private static long evaluationBudget(int exponent) {
        double budget = Math.ceil(1000.0 * Math.pow(1.27, exponent));
        if (!Double.isFinite(budget) || budget >= Long.MAX_VALUE) return Long.MAX_VALUE;
        return Math.max(1L, (long) budget);
    }

    // Writes before-and-after region labels and optimization metrics to CSV.
    private Path writeLabelsCsv(Path shapefile, ShapefileLoader.LoadedData data,
                                List<ComponentOutcome> outcomes) throws IOException {
        Path output = resultFile(shapefile, "_maxp_labels.csv");
        Map<Integer, String> rows = new HashMap<>();
        int nextRegionId = 1;
        for (ComponentOutcome outcome : outcomes) {
            Map<Integer, Double> beforeMetrics = regionOptimizationMetrics(outcome.before());
            Map<Integer, Double> afterMetrics = regionOptimizationMetrics(outcome.after());
            Set<Integer> localRegionIds = new LinkedHashSet<>(beforeMetrics.keySet());
            localRegionIds.addAll(afterMetrics.keySet());
            Map<Integer, Integer> globalRegionIds = new HashMap<>();
            for (int localRegionId : localRegionIds) globalRegionIds.put(localRegionId, nextRegionId++);
            for (int localId = 0; localId < outcome.after().labels.length; localId++) {
                int beforeRegionId = outcome.before().labels[localId];
                int afterRegionId = outcome.after().labels[localId];
                String beforeValue = beforeRegionId == 0 ? "" : Double.toString(beforeMetrics.get(beforeRegionId));
                String afterValue = afterRegionId == 0 ? "" : Double.toString(afterMetrics.get(afterRegionId));
            rows.put(outcome.data().originalIds[localId],
                        globalRegionIds.getOrDefault(beforeRegionId, 0) + "," + beforeValue + ","
                      + globalRegionIds.getOrDefault(afterRegionId, 0) + "," + afterValue);
            }
        }
        try (BufferedWriter writer = Files.newBufferedWriter(output, StandardCharsets.UTF_8)) {
            writer.write("areaCode,beforeRegionId,beforeOptimization,afterRegionId,afterOptimization");
            writer.newLine();
            for (int id = 0; id < data.nodes.length; id++) {
                writer.write(id + "," + rows.getOrDefault(id, "0,,0,"));
                writer.newLine();
            }
        }
        return output;
    }

    // Writes per-component feasibility, quality, and timing summaries to CSV.
    private void writeComponentSummaryCsv(Path shapefile, List<Component> allComponents,
                                          List<ComponentOutcome> outcomes) throws IOException {
        Path output = resultFile(shapefile, "_maxp_components.csv");
        Map<Integer, ComponentOutcome> processed = new HashMap<>();
        for (ComponentOutcome outcome : outcomes) {
            processed.put(outcome.component().componentId(), outcome);
        }
        try (BufferedWriter writer = Files.newBufferedWriter(output, StandardCharsets.UTF_8)) {
            writer.write("componentId,thresholdSum,processed,maxP,constructionSeconds,localSearchSeconds,"
                    + "beforeOptimization,afterOptimization,improvementPercent");
            writer.newLine();
            for (Component component : allComponents) {
                ComponentOutcome outcome = processed.get(component.componentId());
                if (outcome == null) {
                    writer.write(component.componentId() + "," + component.thresholdSum()
                            + ",false,0,0.0,0.0,,,");
                } else {
                    double before = totalOptimizationMetric(outcome.before());
                    double after = totalOptimizationMetric(outcome.after());
                    double improvement = before == 0.0 ? 0.0
                            : (objectiveModes[1] == 1 ? after - before : before - after) / before * 100.0;
                    writer.write(component.componentId() + "," + component.thresholdSum() + ",true,"
                            + outcome.after().regions.size() + ","
                            + outcome.timing().constructionSeconds() + ","
                            + outcome.timing().localSearchSeconds() + "," + before + "," + after + "," + improvement);
                }
                writer.newLine();
            }
        }
    }

    // Creates the result path using the shapefile name and requested suffix.
    private static Path resultFile(Path shapefile, String suffix) throws IOException {
        String fileName = shapefile.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        Path outputDirectory = Path.of("result");
        Files.createDirectories(outputDirectory);
        return outputDirectory.resolve(base + suffix);
    }

    // Collects the selected optimization metric for each region.
    private Map<Integer, Double> regionOptimizationMetrics(State state) {
        Map<Integer, Double> result = new LinkedHashMap<>();
        for (Region region : state.regions.values()) {
            result.put(region.id(), objectiveModes[1] == 1 ? region.cmi() : region.heterogeneity());
        }
        return result;
    }

    // ===== Search state and result types =====
    static final class State {
        final ShapefileLoader.LoadedData data;
        // Labels belong to the current partition, regions maintain their own members, and loaded data holds shared state.
        final int[] labels;
        final Map<Integer, Region> regions = new LinkedHashMap<>();
        final Map<Integer, Set<Integer>> externalNeighborsByRegion = new HashMap<>();
        // The construction phase uses an indexed pool for constant-time random selection and removal of unassigned units.
        IndexedIntSet unassigned;
        IndexedIntSet pu;

        // Creates an empty partition state for the loaded dataset.
        State(ShapefileLoader.LoadedData data) {
            this.data = data;
            labels = new int[data.nodes.length];
        }

        // Adds every parcel to the unassigned pool.
        void initializeUnassigned() {
            unassigned = new IndexedIntSet(labels.length);
            for (int id = 0; id < labels.length; id++) unassigned.add(id);
        }

        // Removes a parcel from the unassigned pool.
        void removeUnassigned(int parcelId) {
            unassigned.remove(parcelId);
        }

        // Adds or removes a parcel from the eligible-move pool.
        void setPu(int parcelId, boolean eligible) {
            if (eligible) pu.add(parcelId);
            else pu.remove(parcelId);
        }

        // Copies labels and region membership into a new state.
        State copy() {
            State result = new State(data);
            System.arraycopy(labels, 0, result.labels, 0, labels.length);
            for (Map.Entry<Integer, Region> entry : regions.entrySet()) {
                result.regions.put(entry.getKey(), entry.getValue().copy());
            }
            return result;
        }
    }

    static final class Move implements IndexedMinHeap.Entry {
        final int parcelId;
        final int fromRegion;
        final int toRegion;
        final double deltaObjective;
        private int heapIndex = -1;
        byte heapKind;

        // Creates a parcel transfer candidate with its objective change.
        Move(int parcelId, int fromRegion, int toRegion, double deltaObjective) {
            this.parcelId = parcelId;
            this.fromRegion = fromRegion;
            this.toRegion = toRegion;
            this.deltaObjective = deltaObjective;
        }

        // Returns the parcel moved by this candidate.
        int parcelId() { return parcelId; }
        // Returns the source region of this candidate.
        int fromRegion() { return fromRegion; }
        // Returns the destination region of this candidate.
        int toRegion() { return toRegion; }
        // Returns the objective change of this candidate.
        double deltaObjective() { return deltaObjective; }

        @Override
        // Returns this move's current heap index.
        public int heapIndex() { return heapIndex; }

        @Override
        // Updates the heap index and clears heap membership when removed.
        public void heapIndex(int index) {
            heapIndex = index;
            if (index < 0) heapKind = 0;
        }

        @Override
        // Compares moves by parcel, regions, and objective change.
        public boolean equals(Object object) {
            if (this == object) return true;
            if (!(object instanceof Move move)) return false;
            return parcelId == move.parcelId && fromRegion == move.fromRegion
                    && toRegion == move.toRegion
                    && Double.compare(deltaObjective, move.deltaObjective) == 0;
        }

        @Override
        // Computes a hash code from the move's identifying values.
        public int hashCode() {
            int result = Integer.hashCode(parcelId);
            result = 31 * result + Integer.hashCode(fromRegion);
            result = 31 * result + Integer.hashCode(toRegion);
            return 31 * result + Double.hashCode(deltaObjective);
        }
    }

    record MoveKey(int parcelId, int fromRegion, int toRegion) {}

    public record RunSettings(DatasetSettings dataset, SearchSettings search) {}

    public record DatasetSettings(Path shapefile, String heterogeneityField, String thresholdField, double threshold) {}

    public record SearchSettings(int constructionIterations, int budgetExponentR, int tabuLength, int parallelism) {}

    private record ComponentTiming(double constructionSeconds, double localSearchSeconds) {}

    private record ComponentValidation(ShapefileLoader.LoadedData data,
                                       List<Component> allComponents, List<Component> validComponents) {}

    private record ComponentOutcome(Component component, ShapefileLoader.LoadedData data,
                                    State before, State after, ComponentTiming timing) {}

    public record Result(int regionCount, double beforeOptimization, double afterOptimization,
                         double constructionSeconds, double localSearchSeconds, Path labelsCsv) {}
}
