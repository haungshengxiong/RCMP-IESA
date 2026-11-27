package maxp.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import maxp.Main;
import maxp.algorithm.MaxPPureAlgorithm;
import org.geotools.api.data.FileDataStore;
import org.geotools.api.data.FileDataStoreFinder;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.data.shapefile.ShapefileDataStore;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.MultiLineString;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;

import java.awt.FileDialog;
import java.awt.Frame;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/** Serves the local Max-P configuration page and map endpoints. */
public final class WebServer {
    private static final int DEFAULT_PORT = 8787;

    private WebServer() {
    }

    /** Starts the local server; an optional first argument selects the port. */
    public static void main(String[] args) throws IOException {
        System.setProperty("java.awt.headless", "false");
        int port = args.length == 0 ? DEFAULT_PORT : Integer.parseInt(args[0]);
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", port), 0);
        server.createContext("/api/choose-shp", WebServer::chooseShapefile);
        server.createContext("/api/preview", WebServer::previewDataset);
        server.createContext("/api/run", WebServer::runSolver);
        server.createContext("/", WebServer::servePage);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
        System.out.printf("RCMP-IESA web interface: http://localhost:%d%n", port);
    }

    /** Opens a local file chooser and returns the selected Shapefile path. */
    private static void chooseShapefile(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "application/json; charset=UTF-8", "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        if (GraphicsEnvironment.isHeadless()) {
            send(exchange, 400, "application/json; charset=UTF-8",
                    "{\"error\":\"Local file selection requires a graphical desktop\"}");
            return;
        }
        try {
            Map<String, String> parameters = parseForm(exchange.getRequestBody().readAllBytes());
            String currentPath = parameters.getOrDefault("path", "");
            Path current = currentPath.isBlank() ? null : Path.of(currentPath);
            FileDialog chooser = new FileDialog((Frame) null, "Select a Shapefile", FileDialog.LOAD);
            chooser.setFilenameFilter((directory, filename) -> filename.toLowerCase().endsWith(".shp"));
            if (current != null) {
                Path directory = Files.isDirectory(current) ? current : current.getParent();
                if (directory != null && Files.isDirectory(directory)) chooser.setDirectory(directory.toString());
                if (Files.isRegularFile(current)) chooser.setFile(current.getFileName().toString());
            }
            chooser.setVisible(true);
            String selectedFile = chooser.getFile();
            String path = selectedFile == null ? "" : Path.of(chooser.getDirectory(), selectedFile)
                    .toAbsolutePath().normalize().toString();
            send(exchange, 200, "application/json; charset=UTF-8",
                    path.isBlank() ? "{\"cancelled\":true}" : "{\"path\":" + quote(path) + "}");
        } catch (java.awt.HeadlessException exception) {
            send(exchange, 400, "application/json; charset=UTF-8",
                    "{\"error\":\"Local file selection requires a graphical desktop\"}");
        }
    }

    /** Returns the bundled single-page interface. */
    private static void servePage(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "text/plain; charset=UTF-8", "Method Not Allowed");
            return;
        }
        try (InputStream input = WebServer.class.getResourceAsStream("/web/index.html")) {
            if (input == null) {
                send(exchange, 404, "text/plain; charset=UTF-8", "Web interface resource not found");
                return;
            }
            String page = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            send(exchange, 200, "text/html; charset=UTF-8", page);
        }
    }

    /** Previews parcel values from a local Shapefile path before the Max-P search starts. */
    private static void previewDataset(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "application/json; charset=UTF-8", "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        try {
            Map<String, String> parameters = parseForm(exchange.getRequestBody().readAllBytes());
            Path shapefile = resolveShapefile(parameters);
            String heterogeneityField = required(parameters, "heterogeneityField");
            String map = buildMapPayload(shapefile, heterogeneityField, Map.of(), "");
            send(exchange, 200, "application/json; charset=UTF-8", map);
        } catch (Exception exception) {
            send(exchange, 400, "application/json; charset=UTF-8",
                    "{\"error\":" + quote(message(exception)) + "}");
        }
    }

    /** Runs Max-P and returns the partition map, CSV content, and summary metrics. */
    private static void runSolver(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "application/json; charset=UTF-8", "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        try {
            Map<String, String> parameters = parseForm(exchange.getRequestBody().readAllBytes());
            Path shapefile = resolveShapefile(parameters);
            String heterogeneityField = required(parameters, "heterogeneityField");
            String thresholdField = required(parameters, "thresholdField");
            double threshold = Double.parseDouble(required(parameters, "threshold"));
            if (!Double.isFinite(threshold)) throw new IllegalArgumentException("Threshold must be finite");

            Main configuration = new Main(
                    shapefile.toString(), thresholdField, heterogeneityField, threshold);
            MaxPPureAlgorithm.Result result = new MaxPPureAlgorithm()
                    .solveForSa(configuration.runSettings());
            Map<Integer, Integer> labels = readAfterLabels(result.labelsCsv());
            String map = buildMapPayload(shapefile, heterogeneityField, labels,
                    Files.readString(result.labelsCsv(), StandardCharsets.UTF_8));
            String body = map.substring(0, map.length() - 1) + ",\"regionCount\":" + result.regionCount()
                    + ",\"beforeOptimization\":" + number(result.beforeOptimization())
                    + ",\"afterOptimization\":" + number(result.afterOptimization()) + "}";
            send(exchange, 200, "application/json; charset=UTF-8", body);
        } catch (Exception exception) {
            send(exchange, 400, "application/json; charset=UTF-8",
                    "{\"error\":" + quote(message(exception)) + "}");
        }
    }

    private static Path resolveShapefile(Map<String, String> parameters) {
        Path shapefile = Path.of(required(parameters, "path")).toAbsolutePath().normalize();
        if (!shapefile.getFileName().toString().toLowerCase().endsWith(".shp")) {
            throw new IllegalArgumentException("Path must point to a .shp file");
        }
        if (!Files.isRegularFile(shapefile)) throw new IllegalArgumentException("Shapefile does not exist: " + shapefile);
        return shapefile;
    }

    /** Builds a compact JSON payload containing parcel polygons and dissolved region boundaries. */
    private static String buildMapPayload(Path shapefile, String heterogeneityField,
                                          Map<Integer, Integer> labels, String csv) throws IOException {
        FileDataStore store = FileDataStoreFinder.getDataStore(shapefile.toFile());
        if (store == null) throw new IllegalArgumentException("Unable to read shapefile: " + shapefile);
        if (store instanceof ShapefileDataStore shapefileStore) shapefileStore.setCharset(charset(shapefile.toFile()));
        List<MapFeature> features = new ArrayList<>();
        Map<Integer, List<Geometry>> regionGeometries = new LinkedHashMap<>();
        try {
            try (SimpleFeatureIterator iterator = store.getFeatureSource().getFeatures().features()) {
                int id = 0;
                while (iterator.hasNext()) {
                    SimpleFeature feature = iterator.next();
                    Geometry geometry = (Geometry) feature.getDefaultGeometry();
                    if (geometry == null) continue;
                    double value = number(feature.getAttribute(heterogeneityField), heterogeneityField);
                    int region = labels.getOrDefault(id, 0);
                    features.add(new MapFeature(id, value, region, geometry));
                    if (region > 0) regionGeometries.computeIfAbsent(region, ignored -> new ArrayList<>()).add(geometry);
                    id++;
                }
            }
        } finally {
            store.dispose();
        }
        StringBuilder body = new StringBuilder("{\"features\":[");
        for (int index = 0; index < features.size(); index++) {
            if (index > 0) body.append(',');
            MapFeature feature = features.get(index);
            body.append("{\"id\":").append(feature.id())
                    .append(",\"value\":").append(number(feature.value()))
                    .append(",\"region\":").append(feature.region())
                    .append(",\"geometry\":").append(geometryJson(feature.geometry())).append('}');
        }
        body.append("],\"boundaries\":[");
        GeometryFactory factory = new GeometryFactory();
        boolean firstBoundary = true;
        for (Map.Entry<Integer, List<Geometry>> entry : regionGeometries.entrySet()) {
            Geometry union = OverlayNGRobust.union(entry.getValue(), factory);
            Geometry boundary = union.getBoundary();
            if (!firstBoundary) body.append(',');
            firstBoundary = false;
            body.append("{\"region\":").append(entry.getKey())
                    .append(",\"geometry\":").append(geometryJson(boundary)).append('}');
        }
        return body.append("],\"csv\":").append(quote(csv)).append('}').toString();
    }

    /** Reads the after-region label column from the solver CSV. */
    private static Map<Integer, Integer> readAfterLabels(Path labelsCsv) throws IOException {
        Map<Integer, Integer> labels = new HashMap<>();
        List<String> lines = Files.readAllLines(labelsCsv, StandardCharsets.UTF_8);
        for (int index = 1; index < lines.size(); index++) {
            String[] columns = lines.get(index).split(",", -1);
            if (columns.length < 4 || columns[0].isBlank()) continue;
            labels.put(Integer.parseInt(columns[0]), columns[3].isBlank() ? 0 : Integer.parseInt(columns[3]));
        }
        return labels;
    }

    /** Converts JTS polygon and line geometries to GeoJSON geometry objects. */
    private static String geometryJson(Geometry geometry) {
        if (geometry instanceof Polygon polygon) {
            StringBuilder coordinates = new StringBuilder("[").append(ringJson(polygon.getExteriorRing().getCoordinates()));
            for (int index = 0; index < polygon.getNumInteriorRing(); index++) {
                coordinates.append(',').append(ringJson(polygon.getInteriorRingN(index).getCoordinates()));
            }
            return "{\"type\":\"Polygon\",\"coordinates\":" + coordinates.append(']') + "}";
        }
        if (geometry instanceof MultiPolygon multiPolygon) {
            StringBuilder coordinates = new StringBuilder("[");
            for (int index = 0; index < multiPolygon.getNumGeometries(); index++) {
                if (index > 0) coordinates.append(',');
                coordinates.append(geometryCoordinates(multiPolygon.getGeometryN(index)));
            }
            return "{\"type\":\"MultiPolygon\",\"coordinates\":" + coordinates.append(']') + "}";
        }
        if (geometry instanceof LineString lineString) {
            return "{\"type\":\"LineString\",\"coordinates\":"
                    + ringJson(lineString.getCoordinates()) + "}";
        }
        if (geometry instanceof MultiLineString multiLineString) {
            StringBuilder coordinates = new StringBuilder("[");
            for (int index = 0; index < multiLineString.getNumGeometries(); index++) {
                if (index > 0) coordinates.append(',');
                coordinates.append(ringJson(multiLineString.getGeometryN(index).getCoordinates()));
            }
            return "{\"type\":\"MultiLineString\",\"coordinates\":" + coordinates.append(']') + "}";
        }
        return "null";
    }

    private static String geometryCoordinates(Geometry geometry) {
        Polygon polygon = (Polygon) geometry;
        StringBuilder coordinates = new StringBuilder("[").append(ringJson(polygon.getExteriorRing().getCoordinates()));
        for (int index = 0; index < polygon.getNumInteriorRing(); index++) {
            coordinates.append(',').append(ringJson(polygon.getInteriorRingN(index).getCoordinates()));
        }
        return coordinates.append(']').toString();
    }

    private static String ringJson(Coordinate[] coordinates) {
        StringBuilder result = new StringBuilder("[");
        for (int index = 0; index < coordinates.length; index++) {
            if (index > 0) result.append(',');
            result.append('[').append(number(coordinates[index].x)).append(',')
                    .append(number(coordinates[index].y)).append(']');
        }
        return result.append(']').toString();
    }

    private static Map<String, String> parseForm(byte[] body) {
        Map<String, String> values = new LinkedHashMap<>();
        String form = new String(body, StandardCharsets.UTF_8);
        for (String pair : form.split("&")) {
            if (pair.isBlank()) continue;
            String[] parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 1 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            values.put(key, value);
        }
        return values;
    }

    private static Charset charset(java.io.File shapefile) {
        Path cpg = shapefile.toPath().resolveSibling(shapefile.getName().replaceFirst("(?i)\\.shp$", ".cpg"));
        if (!Files.isRegularFile(cpg)) return StandardCharsets.UTF_8;
        try {
            return Charset.forName(Files.readString(cpg, StandardCharsets.UTF_8).trim());
        } catch (IOException | IllegalArgumentException ignored) {
            return StandardCharsets.UTF_8;
        }
    }

    private static String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(key + " is required");
        return value.trim();
    }

    private static double number(Object value, String field) {
        if (value == null) throw new IllegalArgumentException("Missing field value: " + field);
        return value instanceof Number number ? number.doubleValue() : Double.parseDouble(value.toString().trim());
    }

    private static String number(double value) {
        return Double.isFinite(value) ? Double.toString(value) : "null";
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n") + "\"";
    }

    private static String message(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank() ? exception.getClass().getSimpleName() : message;
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private record MapFeature(int id, double value, int region, Geometry geometry) {}
}
