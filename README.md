# RCMP-IESA

A Java 17 implementation of heuristic Max-P spatial regionalization. It constructs connected regions that satisfy a user-defined extensive-attribute threshold, assigns unallocated units, and improves the resulting partition with simulated annealing or tabu search.

## Features

- Repeated region-growing construction that retains candidates with the maximum number of regions.
- Enclave assignment to adjacent regions.
- Local search with simulated annealing or tabu search.
- Heterogeneity minimization or compactness-index (CMI) maximization as the optimization objective.
- Strict shared-edge (Rook) adjacency, with optional approximate adjacency from constrained Delaunay triangulation (CDT).
- Connected-component preprocessing and parallel processing of eligible components.
- CSV output for unit labels and component-level metrics.

## Requirements

- JDK 17
- Apache Maven
- A polygon Shapefile with numeric fields for heterogeneity and the extensive attribute

The first Maven build downloads GeoTools dependencies from the OSGeo release repository configured in `pom.xml`.

## Build and Test

```powershell
mvn test
```

## Configure and Run

The current entry point is `maxp.Main`. Before running, update the constants in `src/main/java/maxp/Main.java` for the input Shapefile, attribute fields, threshold, construction iterations, parallelism, search budget, and tabu-list length. The current defaults are:

| Setting | Default |
| --- | --- |
| Shapefile | `data/70k/70k.shp` |
| Heterogeneity field | `households` |
| Extensive-attribute field | `pop2015` |
| Threshold | `50000` |
| Construction iterations | `500` |
| Parallelism | `8` |
| Budget exponent `r` | `35` |
| Tabu-list length | `100` |
| CDT adjacency | `false` |

Run `maxp.Main` from an IDE with the project classpath. The default entry point uses simulated annealing. To use tabu search, switch the active solver call in `Main.main` from `solveForSa` to `solveForTs`.

The `OBJECTIVE_MODES` array controls the construction and optimization objectives. Mode `1` maximizes CMI; mode `2` minimizes within-region heterogeneity. `USE_CDT` controls whether approximate CDT adjacency is added to strict shared-edge adjacency.

## Input Data

The input path points to the `.shp` file. Its associated Shapefile files, such as `.shx` and `.dbf`, must be present alongside it. The configured heterogeneity and extensive-attribute fields must contain numeric values. The `.prj` file is used when available; missing or undefined CRS metadata defaults to WGS84. Source coordinates are retained without reprojection.

Complete Shapefile datasets are available as one ZIP asset per dataset in the GitHub Release named `dataset`. Each ZIP contains only the required Shapefile components; CSV and intermediate files are excluded. Download and extract the required dataset before running.

## Output

Each run writes files to the project-relative `result/` directory:

- `<input-name>_maxp_labels.csv` contains each unit's region labels and per-region objective values before and after local search.
- `<input-name>_maxp_components.csv` contains component feasibility, region counts, phase timings, objective values, and improvement percentages.

## Project Layout

```text
src/main/java/maxp/
  Main.java                    Run configuration and entry point
  algorithm/                   Construction, enclave assignment, and local search
  datastructure/               Search and candidate-selection data structures
  model/                       Spatial units, regions, and connected components
  utils/                       Shapefile loading and adjacency construction
```
