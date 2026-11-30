package maxp.utils;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import maxp.Main;
import maxp.model.ParcelNode;
import org.geotools.api.data.FileDataStore;
import org.geotools.api.data.FileDataStoreFinder;
import org.geotools.api.data.SimpleFeatureSource;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.data.shapefile.ShapefileDataStore;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.operation.relateng.RelateNG;
import org.locationtech.jts.operation.relateng.RelatePredicate;
import org.locationtech.jts.triangulate.polygon.ConstrainedDelaunayTriangulator;

/** Reads attributes and geometries, builds strict shared-edge adjacency, and optionally adds approximate CDT adjacency. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
public final class ShapefileLoader {
    // Loads attributes and geometries, builds adjacency, computes CMI, and writes the adjacency cache.
    public LoadedData loadForComponents(Path shapefile, String heterogeneityField,
                                        String thresholdField) throws Exception {
        if (!Files.isRegularFile(shapefile)) {
            throw new IllegalArgumentException("Shapefile does not exist: " + shapefile);
        }
        String adjacencyType = Main.USE_CDT ? "cdt" : "rook";
        Path cache = cachePath(shapefile);
        Map<Integer, ParcelNode> parcels = Files.isRegularFile(cache)
                ? tryLoadCache(cache, adjacencyType)
                : null;
        boolean cacheHit = parcels != null;
        if (!cacheHit) parcels = new LinkedHashMap<>();
        Map<Integer, Geometry> geometries = loadFeatures(
                shapefile, parcels, heterogeneityField, thresholdField, cacheHit);
        if (!cacheHit) {
            buildRookNeighbors(parcels, geometries);
            if (Main.USE_CDT) buildCdtNeighbors(parcels, geometries);
        }
        long geometryStart = System.nanoTime();
        computeCmi(parcels, geometries);
        double geometryMetricSeconds = (System.nanoTime() - geometryStart) / 1_000_000_000.0;
        if (!cacheHit) saveCache(shapefile, parcels, heterogeneityField, thresholdField, adjacencyType);
        return new LoadedData(parcels, LoadedData.identityIds(parcels.size()), geometryMetricSeconds);
    }

    private static Map<Integer, Geometry> loadFeatures(Path shapefile, Map<Integer, ParcelNode> parcels,
                                                        String heterogeneityField, String thresholdField,
                                                        boolean cacheHit) throws IOException {
        File file = shapefile.toFile();
        FileDataStore store = FileDataStoreFinder.getDataStore(file);
        if (store == null) throw new IOException("Unable to read shapefile: " + shapefile);
        if (store instanceof ShapefileDataStore shapefileStore) shapefileStore.setCharset(charset(file));

        Map<Integer, Geometry> geometries = new LinkedHashMap<>();
        try {
            SimpleFeatureSource source = store.getFeatureSource();
            try (SimpleFeatureIterator iterator = source.getFeatures().features()) {
                int id = 0;
                while (iterator.hasNext()) {
                    SimpleFeature feature = iterator.next();
                    if (!cacheHit) parcels.put(id, new ParcelNode(id,
                            number(feature.getAttribute(heterogeneityField), heterogeneityField),
                            number(feature.getAttribute(thresholdField), thresholdField)));
                    geometries.put(id++, (Geometry) feature.getDefaultGeometry());
                }
            }
        } finally {
            store.dispose();
        }
        return geometries;
    }

    // Builds strict rook adjacency with an envelope index and parallel edge checks.
    private static void buildRookNeighbors(Map<Integer, ParcelNode> parcels,
                                            Map<Integer, Geometry> geometries) {
        STRtree index = new STRtree();
        List<Map.Entry<Integer, Geometry>> entries = new ArrayList<>(geometries.entrySet());
        for (Map.Entry<Integer, Geometry> entry : entries) {
            index.insert(entry.getValue().getEnvelopeInternal(), entry.getKey());
        }
        index.build();

        int workerCount = Math.min(Main.parallelism(), Math.max(1, entries.size()));
        List<NeighborEdge> edges = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        List<Future<List<NeighborEdge>>> futures = new ArrayList<>(workerCount);
        try {
            for (int worker = 0; worker < workerCount; worker++) {
                int fromIndex = worker * entries.size() / workerCount;
                int toIndex = (worker + 1) * entries.size() / workerCount;
                futures.add(executor.submit(() -> findRookNeighborEdges(
                        entries, geometries, index, fromIndex, toIndex)));
            }
            for (Future<List<NeighborEdge>> future : futures) edges.addAll(future.get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Parallel Rook adjacency construction was interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Parallel Rook adjacency construction failed", e.getCause());
        } finally {
            executor.shutdown();
        }

        for (NeighborEdge edge : edges) {
            parcels.get(edge.firstId()).addNeighbor(edge.secondId());
            parcels.get(edge.secondId()).addNeighbor(edge.firstId());
        }
    }

    /** Adds adjacency selected by constrained triangulation and triangle ratios beyond strict shared-edge neighbors. */
    // Adds approximate adjacency edges derived from constrained Delaunay triangulation.
    private static void buildCdtNeighbors(Map<Integer, ParcelNode> parcels,
                                          Map<Integer, Geometry> projected) {
        if (projected.size() < 2) return;
        GeometryFactory factory = new GeometryFactory();
        double bufferDistance = 0.000001;
        List<Geometry> polygons = new ArrayList<>(projected.values());
        // Constrain gap triangulation by parcel boundaries and reuse JTS CDT without crossing parcels or adding vertices.
        Geometry occupied = OverlayNGRobust.union(polygons, factory);
        Geometry gaps = OverlayNGRobust.overlay(occupied.convexHull(), occupied, OverlayNG.DIFFERENCE);
        if (gaps.isEmpty()) return;
        Geometry triangles = ConstrainedDelaunayTriangulator.triangulate(gaps);

        STRtree index = new STRtree();
        Map<Integer, Geometry> bufferedGeometries = new HashMap<>();
        for (var entry : projected.entrySet()) {
            Geometry buffered = entry.getValue().buffer(bufferDistance);
            bufferedGeometries.put(entry.getKey(), buffered);
            index.insert(buffered.getEnvelopeInternal(), entry.getKey());
        }
        index.build();
        // Share the spatial index and buffered polygons as read-only data; each thread filters a contiguous triangle range.
        long[] triangleEdges = new long[triangles.getNumGeometries()];
        int workerCount = Math.min(Main.parallelism(), Math.max(1, triangleEdges.length));
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        List<Future<?>> futures = new ArrayList<>(workerCount);
        try {
            for (int worker = 0; worker < workerCount; worker++) {
                int fromIndex = worker * triangleEdges.length / workerCount;
                int toIndex = (worker + 1) * triangleEdges.length / workerCount;
                futures.add(executor.submit(() -> {
                    for (int triangleIndex = fromIndex; triangleIndex < toIndex; triangleIndex++) {
                        Geometry triangle = triangles.getGeometryN(triangleIndex);
                        if (!(triangle instanceof Polygon) || triangle.getArea() <= 0.0) continue;
                        Geometry bufferedTriangle = triangle.buffer(bufferDistance);
                        @SuppressWarnings("unchecked")
                        List<Integer> candidates = index.query(bufferedTriangle.getEnvelopeInternal());
                        List<Integer> intersecting = new ArrayList<>(3);
                        List<Geometry> intersections = new ArrayList<>(2);
                        for (Integer candidate : candidates) {
                            Geometry intersection = OverlayNGRobust.overlay(bufferedTriangle,
                                    bufferedGeometries.get(candidate), OverlayNG.INTERSECTION);
                            if (!intersection.isEmpty() && intersection.getArea() > 0.0) {
                                intersecting.add(candidate);
                // A third intersecting parcel invalidates the triangle, so no further intersection checks are needed.
                                if (intersecting.size() > 2) break;
                                intersections.add(intersection);
                            }
                        }
                        if (intersecting.size() != 2) continue;
                // Supplement S1.2 retains the larger intersection and discards the smaller vertex-only contact.
                        double base = Math.max(
                                intersectionBaseLength(triangle, intersections.get(0),
                                        bufferedGeometries.get(intersecting.get(0))),
                                intersectionBaseLength(triangle, intersections.get(1),
                                        bufferedGeometries.get(intersecting.get(1))));
                        if (base <= 0.0) continue;
                        double height = 2.0 * triangle.getArea() / base;
                        double longestSide = longestTriangleSide(triangle);
                        if (height / base > 2.0 || longestSide / base > 3.0) continue;
                        int firstId = intersecting.get(0);
                        int secondId = intersecting.get(1);
                        triangleEdges[triangleIndex] = edgeKey(firstId, secondId);
                    }
                }));
            }
            for (Future<?> future : futures) future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Parallel CDT filtering was interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Parallel CDT filtering failed", e.getCause());
        } finally {
            executor.shutdown();
        }
        // Aggregate in original triangle order; zero means no edge was generated and preserves stable adjacency insertion order.
        Set<Long> edges = new HashSet<>();
        for (long edge : triangleEdges) {
            if (edge != 0) edges.add(edge);
        }

        for (Long edge : edges) {
            int firstId = (int) (edge >> 32);
            int secondId = (int) (long) edge;
            ParcelNode first = parcels.get(firstId);
            ParcelNode second = parcels.get(secondId);
            first.addNeighbor(secondId);
            second.addNeighbor(firstId);
        }
    }

    // Computes parcel-level CMI values and releases the source geometries.
    private static void computeCmi(Map<Integer, ParcelNode> parcels,
                                   Map<Integer, Geometry> geometries) {
        List<Map.Entry<Integer, Geometry>> entries = new ArrayList<>(geometries.entrySet());
        int workerCount = Math.min(Main.parallelism(), Math.max(1, entries.size()));
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        List<Future<?>> futures = new ArrayList<>(workerCount);
        try {
            for (int worker = 0; worker < workerCount; worker++) {
                int fromIndex = worker * entries.size() / workerCount;
                int toIndex = (worker + 1) * entries.size() / workerCount;
                futures.add(executor.submit(() -> {
                    for (int index = fromIndex; index < toIndex; index++) {
                        Map.Entry<Integer, Geometry> entry = entries.get(index);
                        computeMetric(entry.getValue(), parcels.get(entry.getKey()));
                    }
                }));
            }
            for (Future<?> future : futures) future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Parallel CMI preprocessing was interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Parallel CMI preprocessing failed", e.getCause());
        } finally {
            executor.shutdownNow();
        }
        geometries.clear();
    }

    private static List<NeighborEdge> findRookNeighborEdges(
            List<Map.Entry<Integer, Geometry>> entries,
            Map<Integer, Geometry> geometries,
            STRtree index,
            int fromIndex,
            int toIndex) {
        List<NeighborEdge> edges = new ArrayList<>();
        for (int entryIndex = fromIndex; entryIndex < toIndex; entryIndex++) {
            Map.Entry<Integer, Geometry> entry = entries.get(entryIndex);
            int firstId = entry.getKey();
            RelateNG relate = RelateNG.prepare(entry.getValue());
            for (Object candidate : index.query(entry.getValue().getEnvelopeInternal())) {
                int secondId = (Integer) candidate;
                if (secondId <= firstId) continue;
                Geometry second = geometries.get(secondId);
                if (relate.evaluate(second, "F***1****")) {
                    edges.add(new NeighborEdge(firstId, secondId));
                }
            }
        }
        return edges;
    }

    private record NeighborEdge(int firstId, int secondId) {}

    /** Excludes vertex-only contact and reuses the intersection to obtain half the largest polygon perimeter as the base length. */
    private static double intersectionBaseLength(Geometry triangle, Geometry intersection, Geometry bufferedParcel) {
        Coordinate[] corners = triangle.getCoordinates();
        boolean sharesSide = false;
        for (int side = 0; side < 3; side++) {
        // Avoid side-location conflicts in the legacy RelateOp near small buffers at large coordinates.
            if (RelateNG.relate(bufferedParcel, triangle.getFactory().createLineString(
                    new Coordinate[]{corners[side], corners[side + 1]}), RelatePredicate.covers())) {
                sharesSide = true;
                break;
            }
        }
        if (!sharesSide) return 0.0;
        double perimeter = 0.0;
        for (int index = 0; index < intersection.getNumGeometries(); index++) {
            Geometry part = intersection.getGeometryN(index);
            if (part instanceof Polygon) perimeter = Math.max(perimeter, part.getLength());
        }
        return perimeter / 2.0;
    }

    private static long edgeKey(int firstId, int secondId) {
        int first = Math.min(firstId, secondId);
        int second = Math.max(firstId, secondId);
        return (((long) first) << 32) | (second & 0xffffffffL);
    }

    private static double longestTriangleSide(Geometry triangle) {
        Coordinate[] coordinates = triangle.getCoordinates();
        double longest = 0.0;
        for (int index = 0; index < 3; index++) {
            longest = Math.max(longest, coordinates[index].distance(coordinates[(index + 1) % 3]));
        }
        return longest;
    }

    // Computes one parcel's area moments and centroidal polar moment of inertia.
    private static void computeMetric(Geometry geometry, ParcelNode parcel) {
        Coordinate origin = geometry.getCoordinate();
        if (origin == null) throw new IllegalArgumentException("Missing geometry: " + parcel.id());
        Moments moments = new Moments();
        for (int i = 0; i < geometry.getNumGeometries(); i++) {
            Geometry part = geometry.getGeometryN(i);
            if (!(part instanceof Polygon polygon)) {
                throw new IllegalArgumentException("Only Polygon or MultiPolygon geometries are supported: " + parcel.id());
            }
            addPolygonMoments(polygon, origin, moments);
        }
        if (moments.area <= 1e-12) throw new IllegalArgumentException("Geometry area is invalid: " + parcel.id());
        double centroidX = moments.momentX / moments.area;
        double centroidY = moments.momentY / moments.area;
        double inertiaX = moments.inertiaX0 - moments.area * centroidY * centroidY;
        double inertiaY = moments.inertiaY0 - moments.area * centroidX * centroidX;
        parcel.setMetric(moments.area, centroidX + origin.x, centroidY + origin.y,
                Math.max(0.0, inertiaX) + Math.max(0.0, inertiaY));
    }

    // Accumulates exterior and interior ring moments for one polygon.
    private static void addPolygonMoments(Polygon polygon, Coordinate origin, Moments target) {
        addRingMoments(polygon.getExteriorRing().getCoordinates(), origin, 1.0, target);
        for (int i = 0; i < polygon.getNumInteriorRing(); i++) {
            addRingMoments(polygon.getInteriorRingN(i).getCoordinates(), origin, -1.0, target);
        }
    }

    // Accumulates signed area, first moments, and second moments for one ring.
    private static void addRingMoments(Coordinate[] coordinates, Coordinate origin,
                                       double desiredSign, Moments target) {
        if (coordinates.length < 3) return;
        double area2 = 0.0;
        double momentX3 = 0.0;
        double momentY3 = 0.0;
        double inertiaX12 = 0.0;
        double inertiaY12 = 0.0;
        for (int i = 0; i < coordinates.length - 1; i++) {
            double xi = coordinates[i].x - origin.x;
            double yi = coordinates[i].y - origin.y;
            double xj = coordinates[i + 1].x - origin.x;
            double yj = coordinates[i + 1].y - origin.y;
            double cross = xi * yj - xj * yi;
            area2 += cross;
            momentX3 += (xi + xj) * cross;
            momentY3 += (yi + yj) * cross;
            inertiaX12 += (yi * yi + yi * yj + yj * yj) * cross;
            inertiaY12 += (xi * xi + xi * xj + xj * xj) * cross;
        }
        if (Math.abs(area2) <= 1e-12) return;
        double orientation = area2 >= 0.0 ? 1.0 : -1.0;
        double sign = desiredSign * orientation;
        target.area += sign * area2 / 2.0;
        target.momentX += sign * momentX3 / 6.0;
        target.momentY += sign * momentY3 / 6.0;
        target.inertiaX0 += sign * inertiaX12 / 12.0;
        target.inertiaY0 += sign * inertiaY12 / 12.0;
    }

    private static Path cachePath(Path shapefile) {
        String name = shapefile.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return shapefile.resolveSibling((dot > 0 ? name.substring(0, dot) : name) + ".csv");
    }

    private static void saveCache(Path shapefile, Map<Integer, ParcelNode> parcels,
                                  String heterogeneityField, String thresholdField,
                                  String adjacencyType) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(cachePath(shapefile), StandardCharsets.UTF_8)) {
            writer.write("#adjacencyType=" + adjacencyType + "\n");
            writer.write("areaCode," + heterogeneityField + "," + thresholdField + ",neighbors\n");
            for (ParcelNode parcel : parcels.values()) {
                writer.write(parcel.id() + "," + parcel.heterogeneity() + ","
                        + parcel.thresholdValue() + "," + encodeNeighbors(parcel) + "\n");
            }
        }
    }

    private static Map<Integer, ParcelNode> tryLoadCache(Path cache, String adjacencyType) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(cache, StandardCharsets.UTF_8)) {
            String line;
            String cachedAdjacencyType = null;
            while ((line = reader.readLine()) != null && line.startsWith("#")) {
                if (line.startsWith("#adjacencyType=")) {
                    cachedAdjacencyType = line.substring("#adjacencyType=".length()).trim();
                }
            }
            if (!adjacencyType.equalsIgnoreCase(cachedAdjacencyType)) return null;

            Map<Integer, ParcelNode> parcels = new LinkedHashMap<>();
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                String[] values = line.split(",", -1);
                int id = Integer.parseInt(values[0]);
                ParcelNode parcel = new ParcelNode(id, Double.parseDouble(values[1]),
                        Double.parseDouble(values[2]));
                for (Integer neighbor : decodeNeighbors(values[3])) parcel.addNeighbor(neighbor);
                parcels.put(id, parcel);
            }
            return parcels;
        }
    }

    private static String encodeNeighbors(ParcelNode parcel) {
        StringBuilder value = new StringBuilder();
        for (Integer neighbor : parcel.neighbors()) {
            if (!value.isEmpty()) value.append('|');
            value.append(neighbor);
        }
        return value.toString();
    }

    private static List<Integer> decodeNeighbors(String value) {
        if (value.isEmpty()) return List.of();
        List<Integer> neighbors = new ArrayList<>();
        for (String encoded : value.split("\\|")) neighbors.add(Integer.parseInt(encoded));
        return neighbors;
    }

    // Reads the sidecar code-page file used by the Shapefile DBF attributes.
    private static Charset charset(File shapefile) {
        Path cpg = shapefile.toPath().resolveSibling(
                shapefile.getName().replaceFirst("(?i)\\.shp$", ".cpg"));
        if (!Files.isRegularFile(cpg)) return StandardCharsets.UTF_8;
        try {
            return Charset.forName(Files.readString(cpg, StandardCharsets.UTF_8).trim());
        } catch (java.io.IOException | IllegalArgumentException ignored) {
            return StandardCharsets.UTF_8;
        }
    }

    // Converts a numeric attribute value to a double.
    private static double number(Object value, String field) {
        if (value == null) throw new IllegalArgumentException("Missing field value: " + field);
        if (value instanceof Number number) return number.doubleValue();
        return Double.parseDouble(value.toString().trim());
    }

    /** Parcels and shared read-only arrays from one load; partition copies do not duplicate this data. */
    public static final class LoadedData {
        private final Map<Integer, ParcelNode> parcels;
        public final ParcelNode[] nodes;
        public final int[][] adjacency;
        public final double[] heterogeneity;
        public final int[] originalIds;
        public final double geometryMetricSeconds;

        private LoadedData(Map<Integer, ParcelNode> parcels, int[] originalIds) {
            this(parcels, originalIds, 0.0);
        }

        private LoadedData(Map<Integer, ParcelNode> parcels, int[] originalIds, double geometryMetricSeconds) {
            this.parcels = parcels;
            this.originalIds = originalIds;
            this.geometryMetricSeconds = geometryMetricSeconds;
            nodes = new ParcelNode[parcels.size()];
            adjacency = new int[parcels.size()][];
            heterogeneity = new double[parcels.size()];
            for (ParcelNode parcel : parcels.values()) {
                int id = parcel.id();
                nodes[id] = parcel;
                heterogeneity[id] = parcel.heterogeneity();
                adjacency[id] = parcel.neighbors().stream().mapToInt(Integer::intValue).toArray();
            }
        }

        public LoadedData subset(List<Integer> sourceIds) {
            Map<Integer, Integer> localIds = new LinkedHashMap<>();
            for (int index = 0; index < sourceIds.size(); index++) localIds.put(sourceIds.get(index), index);
            Map<Integer, ParcelNode> localParcels = new LinkedHashMap<>();
            int[] localOriginalIds = new int[sourceIds.size()];
            for (int index = 0; index < sourceIds.size(); index++) {
                int sourceId = sourceIds.get(index);
                ParcelNode source = parcels.get(sourceId);
                ParcelNode local = new ParcelNode(index, source.heterogeneity(), source.thresholdValue());
                local.setMetric(source.area(), source.centroidX(), source.centroidY(), source.inertiaG());
                localParcels.put(index, local);
                localOriginalIds[index] = originalIds[sourceId];
            }
            for (int index = 0; index < sourceIds.size(); index++) {
                ParcelNode source = parcels.get(sourceIds.get(index));
                ParcelNode local = localParcels.get(index);
                for (int neighborId : source.neighbors()) {
                    Integer localNeighborId = localIds.get(neighborId);
                    if (localNeighborId != null) local.addNeighbor(localNeighborId);
                }
            }
            return new LoadedData(localParcels, localOriginalIds);
        }

        public Map<Integer, ParcelNode> parcels() {
            return parcels;
        }

        private static int[] identityIds(int size) {
            int[] ids = new int[size];
            for (int id = 0; id < size; id++) ids[id] = id;
            return ids;
        }
    }

    private static final class Moments {
        private double area;
        private double momentX;
        private double momentY;
        private double inertiaX0;
        private double inertiaY0;
    }
}
