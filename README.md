<p align="center">
  <img src="docs/images/logo.png" alt="Distant Adventures" width="520" />
</p>

<p align="center">
  <strong>A lightweight, hybrid Level of Detail (LOD) rendering mod for Better Than Adventure! (BTA) 8.0.1</strong><br />
  <em>Babric / Fabric Loader · Java 17 · OpenGL 4.1 Core · Up to 256 Chunks (4,096 Blocks)</em>
</p>

<p align="center">
  <a href="https://github.com/m4ster-pepi/distant_adventures/raw/main/distantadventures-0.1.0%2B8.0.1.jar"><strong>Download distantadventures-0.1.0+8.0.1.jar</strong></a>
  &nbsp;&middot;&nbsp;
  <a href="https://github.com/m4ster-pepi/distant_adventures/releases">GitHub Releases</a>
  &nbsp;&middot;&nbsp;
  <a href="#player-guide">Player Guide</a>
</p>

---

**Distant Adventures** extends Overworld visibility up to **256 chunks (4,096 blocks)** while keeping GPU and CPU overhead low enough for integrated graphics (developed and tested on AMD Radeon Vega 10) by combining three seamlessly connected rendering layers:

1. **Layers 1 & 2 — 3D Multi-Span Voxel LODs:** Full-detail (`Step 1`) and subsampled (`Step 2` / `Step 4`) 3D voxel terrain preserving overhangs, arches, bridges, multi-story player builds, glass windows, geological cliff strata, Glacier Voronoi snow sheets, 11 species of BTA 3D trees, smooth lighting AO, and 100% live resource pack textures.
2. **Layer 3 — Stylized Horizon (Choice of Two Engines):**
   - **Multiplane 2D Cutout Rings** (*Cartoon multiplane* inspired): Concentric full-granularity terrain silhouettes with smooth carousel dive-and-rise transitions, a `0%`–`100%` distance height-boost slider, distant billboard sapling forests, and rugged per-texel 5-material biome blending.
   - **CDLOD Low-Poly Terrain:** World-anchored continuous geomorphing triangle quadtree patches (`Lowest` through `Insane` density) with watertight edge locking, distant billboard sapling groves, and lockstep dive-and-rise handoff into Voxel LODs.
3. **Distant 3D Ocean & Celestial-Occluding Transition Wall:** Smoothly blended flat ocean plane with frozen ocean ice, Glacier Voronoi snow floes, and a pre-sky opaque vertical ocean wall that prevents the sun, moon, and stars from bleeding beneath the horizon waterline.

---

## AI Usage

This mod was developed with AI assistance using **Google Antigravity** (powered by **Google Gemini** models) alongside the human author (**m4ster_pepi**), who directed the design, visual style, features, and in-game testing.

AI was used for:
- Implementing and refactoring the Java 17 mod codebase, SpongePowered Mixins, and OpenGL 4.1 Core GLSL shaders.
- Inspecting BTA 8.0.1 classes/bytecode to ensure compatibility with BTA's renderer, worldgen, block models, and UI APIs.
- Diagnosing rendering issues, concurrency bugs, and performance bottlenecks, and writing code commentary and documentation.

---

## Screenshots

### Low-Poly Horizon

| | |
| :---: | :---: |
| ![Low-Poly 1](docs/images/lowpoly_1.jpg) | ![Low-Poly 2](docs/images/lowpoly_2.jpg) |
| ![Low-Poly 3](docs/images/lowpoly_3.jpg) | ![Low-Poly 4](docs/images/lowpoly_4.jpg) |

### Cartoon Multiplane Horizon

| | |
| :---: | :---: |
| ![Multiplane 1](docs/images/multiplane_1.jpg) | ![Multiplane 2](docs/images/multiplane_2.jpg) |

![Multiplane 3](docs/images/multiplane_3.jpg)

### Man-Made Structures

| | |
| :---: | :---: |
| ![Structures 1](docs/images/structures_1.jpg) | ![Structures 2](docs/images/structures_2.jpg) |
| ![Structures 3](docs/images/structures_3.jpg) | ![Structures 4](docs/images/structures_4.jpg) |

![Structures 5](docs/images/structures_5.jpg)

### Isometric Photo Mode

![Photo Mode](docs/images/photo_mode.jpg)

---

## Table of Contents

- [AI Usage](#ai-usage)
- [Screenshots](#screenshots)
- [Player Guide](#player-guide)
  - [Download, Requirements & Installation](#download-requirements--installation)
  - [Controls & Hotkeys](#controls--hotkeys)
  - [Configuring LODs in Video Settings](#configuring-lods-in-video-settings)
  - [Interactive Radial LOD Graph & Presets](#interactive-radial-lod-graph--presets)
  - [Choosing a Horizon Style: Multiplane vs. Low-Poly](#choosing-a-horizon-style-multiplane-vs-low-poly)
  - [Weather-Synced Fog](#weather-synced-fog)
  - [Isometric Photo Mode](#isometric-photo-mode)
  - [Pre-Existing Worlds, Disk Cache & Resource Packs](#pre-existing-worlds-disk-cache--resource-packs)
  - [Performance Tips & Troubleshooting](#performance-tips--troubleshooting)
- [Technical Architecture & Codebase Map](#technical-architecture--codebase-map)
- [Distant Horizons Attribution & Code Provenance](#distant-horizons-attribution--code-provenance)
- [Building from Source](#building-from-source)
- [License](#license)

---

## Player Guide

### Download, Requirements & Installation

- **Direct Download:** [`distantadventures-0.1.0+8.0.1.jar`](https://github.com/m4ster-pepi/distant_adventures/raw/main/distantadventures-0.1.0%2B8.0.1.jar) (or check [GitHub Releases](https://github.com/m4ster-pepi/distant_adventures/releases))

| Requirement | Version |
|---|---|
| **Better Than Adventure! (BTA)** | `8.0.1` |
| **Fabric Loader (Babric for BTA)** | `0.18.4-bta.11` or compatible |
| **HalpLibe** | `6.2.0+8.0.1` |
| **ModMenu (optional)** | `5.0.2` |
| **Java** | Java 17 |
| **GPU / OpenGL** | OpenGL 4.1 Core Profile (standard for BTA 8.0.1) |

**Installation (Prism Launcher / Babric):**
1. Download `distantadventures-0.1.0+8.0.1.jar` from the link above.
2. Copy the JAR into your BTA 8.0.1 Babric instance's `minecraft/mods/` folder (alongside HalpLibe).
3. Launch the game. When you create or load an Overworld save, BTA's loading screen displays four quick LOD initialization stages (`Loading LOD cache...`, `Scanning existing world chunks...`, `Generating nearby LODs...`, `Preparing ocean & distant horizon...`).

> **Note:** Distant Adventures is strictly active in the **Overworld** (`dim 0`). Other dimensions (Nether, Paradise, etc.) render pure vanilla automatically. When you go deep underground inside enclosed caves or tunnels, LOD draw calls automatically fade out so distant oceans never appear at the end of a mine shaft (open-air quarries and underwater ocean swimming keep LODs active!).

---

### Controls & Hotkeys

| Key | Action |
|---|---|
| **`F6`** | Instantly toggles Distant Adventures LODs **ON / OFF** in-game (prints confirmation in chat). |
| **`C`** *(BTA Zoom)* | Holding BTA's native zoom key dynamically magnifies voxel LOD detail in the direction you are viewing, promoting distant subsampled regions to higher detail while zoomed in. |

All other configuration lives cleanly inside BTA's native **Options → Video Settings** menu (and **Isometric Photo Mode**).

---

### Configuring LODs in Video Settings

Open **Options → Video Settings** and scroll down to the **Distant Adventures (LOD)** category:

| Option | Range / Values | Description |
|---|---|---|
| **Enable LODs** | `ON` / `OFF` | Master toggle for all Distant Adventures LOD rendering (same as pressing `F6`). |
| **Interactive Radial LOD Graph** | Embedded widget | Visual top-down radar to resize every LOD layer, switch horizon styles, adjust ring count / polygon density, toggle Flat Ocean, or apply presets (details below). |
| **Weather-Synced Fog** | `ON` / `OFF` | When `ON`, fog dynamically tightens with BTA weather (from Slight Fog at max LOD range on Clear days down to vanilla render distance in heavy Fog). When `OFF`, stays locked to Slight Fog scaled to your farthest active LOD layer. |
| **Multiplane Carousel Animation** | `ON` / `OFF` | Enables smooth dive-and-rise horizon transitions (Multiplane / Low-Poly dives into the sea at the exact moment approaching Voxel LODs rise out of the sea). |
| **Multiplane Height Boost** | `OFF` (`0%`) – `100%` | Continuous slider controlling distance-based vertical exaggeration on far Multiplane rings (`0%` = pure 1:1 terrain elevation; `100%` = dramatic distant mountain silhouettes). Approaching rings smoothly shrink back to 1:1 height in real time so there is no snap during carousel transitions. |
| **Voxel LOD Rise Animation** | `ON` / `OFF` | Smoothly raises newly loaded voxel LOD regions out of the ocean and submerges them at the outer voxel boundary. |
| **Distant Billboard Trees** | `ON` / `OFF` | Renders camera-facing 2D sapling billboards matching BTA's exact biome tree species on both Low-Poly hills and Multiplane mountains (using live resource pack sapling textures). |
| **Apply & Recalculate LODs** | Button (`Recalculate LODs`) | Deletes the current world's `.lod` cache on disk and rebuilds all LODs cleanly from your saved `.mcr` chunks and world seed. |

---

### Interactive Radial LOD Graph & Presets

The **LOD Graph** embedded in Video Settings gives you a player-centered top-down map of every rendering layer out to **256 chunks (4,096 blocks)**:

- **Gold Square:** Your active vanilla BTA Render Distance.
- **Cyan Ring (`Ocean Blend`):** Smooth overlap transition width between vanilla water and the distant ocean plane.
- **Green Ring (`Full Voxels`):** Layer 1 — `Step 1` 1:1 full-detail 3D voxel LODs.
- **Amber Ring (`Sub Voxels`):** Layer 2 — `Step 2` / `Step 4` subsampled 3D voxel LODs.
- **Violet Ring (`Horizon`):** Layer 3 — Outer Multiplane Rings or Low-Poly CDLOD horizon radius (up to 256 chunks).

**Tips for using the graph:**
- **Drag any ring handle** directly on the radar (handles are angularly staggered so you can still grab overlapping rings) or use the fine **`-` / `+`** buttons in the sidebar.
- **Shrink any layer to `0` to disable it cleanly:**
  - Shrinking `Full Voxels` and `Sub Voxels` to `0` disables voxel LODs completely and anchors your chosen Layer 3 horizon + Flat Ocean directly at the vanilla chunk edge (ultra-lightweight!).
  - Shrinking `Horizon` down to `Sub Voxels` (or setting `Rings` to `0`) runs pure Voxel LODs with no Layer 3 horizon.
- **Zoom (`32` / `64` / `128` / `256` ch)** and **`Sqrt / Lin`** scale buttons let you inspect inner voxel layers or outer 256-chunk horizons comfortably.
- **Flat Ocean toggle:** Enables or disables the distant 3D ocean surface (including frozen ocean ice and Glacier Voronoi snow floes).

**Built-in One-Click Presets:**

| Preset | Full Voxels | Sub Voxels | Horizon | Rings | Flat Ocean | Best For |
|---|---:|---:|---:|---:|:---:|---|
| **Light** | 12 ch | 24 ch | 64 ch | 6 | ON | Low-end laptops / maximum FPS |
| **Medium** | 24 ch | 48 ch | 96 ch | 8 | ON | Balanced default experience |
| **High Range** | 32 ch | 64 ch | 160 ch | 12 | ON | Sweeping vistas on mid-range GPUs |
| **Ultra 256** | 48 ch | 96 ch | 256 ch | 16 | ON | Maximum 4,096-block horizon |
| **Only Voxels** | 32 ch | 64 ch | 64 ch | 0 | OFF | Classic Distant-Horizons-style voxel-only look |
| **Multiplanes** | 0 ch | 0 ch | 128 ch | 12 | ON | Ultra-lightweight stylized horizon straight from vanilla chunks |

---

### Choosing a Horizon Style: Multiplane vs. Low-Poly

Inside the LOD Graph sidebar, click the **Style** toggle to switch Layer 3 between two completely different distant horizon engines:

1. **`Multiplane` (Cartoon Multiplane Cutout Rings):**
   - Renders `0`–`16` concentric vertical terrain cutout rings at full 1-block vertical granularity with crisp black pixel-art ridge outlines, 5-material rugged texel transitions (Grass, Snow, Sand, Stone, Scorched Earth), and forested billboard sapling clusters across both crests and mountain slopes.
   - Extremely cheap on CPU & GPU even at 256 chunks, pairs with the **Multiplane Height Boost** slider (`OFF`–`100%`) and **Multiplane Carousel Animation**.
2. **`Low-Poly` (CDLOD Continuous Triangle Terrain):**
   - Renders world-anchored continuous 3D triangle terrain patches using 4 nested quadtree levels (`128m` → `1024m`) with GPU vertex geomorphing (zero holes or popping as patches subdivide when you approach).
   - Replaces the `Rings` control in the sidebar with **Polygon Density** across 7 tiers: `Lowest` (`4×4`), `Low` (`8×8`), `Med` (`12×12`), `High` (`20×20`), `Ultra` (`32×32`), `Extreme` (`48×48`), and `Insane` (`64×64` — 2-block vertex spacing on near patches).
   - Uses live texture-pack grass (pure BTA biome tint), snow, sand, stone, and scorched earth with pixelated rugged borders, clustered billboard sapling forests, and lockstep dive-and-rise handoff into Voxel LODs.

---

### Weather-Synced Fog

All layers—Vanilla terrain, Voxel LODs, Distant Ocean, Pre-Sky Ocean Wall, Multiplane Rings, and Low-Poly Terrain—share a single unified 3D eye-space fog curve (`0.0` → `1.0`).

- **Weather-Synced Fog `ON` (Default):** Tracks BTA's live weather system smoothly over time:
  - **Clear:** Gentle atmospheric haze scaled proportionally to your farthest active LOD layer (even at 256 chunks, distant mountains stay legible without whiteout).
  - **Rain / Snow:** Tightens smoothly into misty visibility.
  - **Storm:** Dense atmospheric visibility.
  - **Fog Weather:** Tightens all the way down to your exact vanilla BTA Render Distance.
- **Weather-Synced Fog `OFF`:** Locks visibility to the clear **Slight Fog (Max Range)** baseline regardless of weather.

---

### Isometric Photo Mode

Distant Adventures integrates directly with BTA's **Isometric Photo Mode**:

- Open Photo Mode and look under the **Shader Intensity** slider on the right sidebar for the **`Show LODs: ON / OFF`** button.
- When **ON**, orthographic near/far clip planes automatically expand to cover your entire active LOD horizon and Photo Mode's **Fog** slider scales proportionally across the full LOD range—allowing you to capture vast isometric world panoramas seamlessly blending vanilla terrain, voxel LODs, distant oceans, and horizons.
- Toggle **OFF** anytime to compare or take pure vanilla isometric shots.

---

### Pre-Existing Worlds, Disk Cache & Resource Packs

- **Safe on Existing Saves:** Before procedurally synthesizing any distant chunk from the world seed, Distant Adventures checks live loaded chunks and existing `.mcr` region files on disk. Real saved chunks are flagged in each region's 64-bit `realChunkMask` so your player-built structures and terrain from older BTA versions are **never overwritten** by procedural generation.
- **Disk Cache Location:** Cached 3D multi-span LOD regions (`r.<rx>.<rz>.lod`, GZIP binary format v21 with string block-key palettes) are stored per world inside:
  ```
  <world_save>/data/distant_adventures/dim_0/
  ```
  You can safely delete this folder—or click **Recalculate LODs** in Video Settings—at any time without affecting your Minecraft world save.
- **Resource Pack Support:** Voxel LODs, Ocean water/ice/glacier snow, Multiplane Rings, Low-Poly Horizons, and Distant Billboard Trees all sample BTA's live `TextureRegistry.worldAtlas` and `BlockModelDispatcher` directly. Switching resource packs hot-reloads all LOD textures, biome tints, and the 9-slice LOD Graph UI automatically.

---

### Performance Tips & Troubleshooting

- **Integrated GPUs (e.g., AMD Vega / Intel UHD):** Start with the **`Medium`** or **`Light`** preset, or use **`Multiplanes`** (Voxel LODs at `0`) for a massive 128–256 chunk horizon at virtually zero framerate cost.
- **Low-Poly Density Tuning:** `Med` (`12×12`) and `High` (`20×20`) offer the best visual-to-FPS balance; `Extreme` (`48×48`) and `Insane` (`64×64`) generate dense near-field meshes intended for faster GPUs.
- **Advanced Config File:** Additional parameters live in `config/distant_adventures.properties` (for example, `workerThreads`, `diskCacheEnabled`, `proceduralGenEnabled`, `lodBrightness`).
- **Seeing Outdated Terrain After Editing a World Externally?** Click **Recalculate LODs** in **Video Settings → Distant Adventures (LOD)** to rebuild the disk cache cleanly.

---

## Technical Architecture & Codebase Map

Distant Adventures compiles against BTA 8.0.1's custom **OpenGL 4.1 Core Profile** renderer (`GLRenderer`, `Shader`, `UniformBlockManager`, `Matrices` / `FogState` UBOs) using **34 Java classes** organized by responsibility:

```
src/main/java/turniplabs/distantadventures/
├── DistantAdventures.java                  # Babric/HalpLibe mod entrypoint
├── config/
│   └── DistantAdventuresConfig.java        # Properties persistence, presets, layer clamping
├── gui/
│   ├── LodDistanceGraphComponent.java      # Embedded 9-slice interactive radial LOD radar UI
│   └── ActionButtonComponent.java          # Native BTA options action button
├── lod/
│   ├── LodManager.java                     # Central orchestrator: radial streaming, .mcr reader,
│   │                                       #   adaptive ocean, underground guard, dual GL passes
│   ├── LodRegion.java                      # 8x8 chunk spatial region, 6-direction greedy mesher,
│   │                                       #   dual solid/translucent masks, MemoryUtil staging
│   ├── LodChunk.java                       # 16x16 packed 64-bit 3D RLE vertical-span column data
│   ├── ChunkDirtyFlag.java                 # Duck interface for O(1) dirty-chunk deduplication
│   ├── SharedIndexBuffer.java              # Static shared quad EBO (262,144 quads)
│   ├── color/
│   │   └── LodColorResolver.java           # Live atlas average colors, BTA seasonal/biome colormaps,
│   │                                       #   ocean surface classification (Normal/Frozen/Glacier)
│   ├── procedural/
│   │   ├── ProceduralLodGenerator.java     # Fast Perlin chunk synth, Glacier IceFloeLargeFeature
│   │   │                                   #   replication, rock strata, 1-column horizon sampler
│   │   └── ProceduralTreeSynthesizer.java  # 11-species / 34-variant 3D trees + billboard tree solver
│   ├── shader/
│   │   ├── LodSolidShader.java             # GL 4.1 Core voxel shader (Standard + Early-Z Fast Opaque)
│   │   └── LodWaterShader.java             # Ocean plane, Glacier Voronoi floes, pre-sky wall shader
│   ├── storage/
│   │   └── LodDiskCache.java               # Atomic GZIP v21 binary region cache w/ string palette
│   ├── stylized/
│   │   ├── MultiplaneLodRenderer.java      # Async Multiplane 2D cutout ring builder & renderer
│   │   ├── MultiplaneLodShader.java        # Live atlas 5-material rugged borders + continuous height boost
│   │   ├── LowPolyTriangleLodRenderer.java # World-anchored 4-level CDLOD quadtree renderer
│   │   ├── LowPolyTriangleLodShader.java   # CDLOD vertex geomorphing + uVoxelReadyTex dive/rise
│   │   ├── BillboardTreeLodShader.java     # Shared instanced 2D sapling billboard shader (Low-Poly & Multiplane)
│   │   ├── FlatOceanLodRenderer.java       # Async 3D ocean prism + static unit-cylinder wall
│   │   ├── FastTerrainSampler.java         # Unified thread-safe horizon terrain & biome sampler
│   │   └── FastSimplexNoise.java           # Zero-allocation 2D Simplex noise utility
│   └── texture/
│       └── BlockTextureRegistry.java       # Universal block-model UV LUT (4x4096 RGBA32F) + O(1) bitmasks
└── mixin/
    ├── WorldRendererMixin.java             # Pre-sky ocean wall, solid/water passes, zFar/ortho/zoom hooks
    ├── FogManagerMixin.java                # Coherent cross-layer, weather-synced & Photo Mode fog
    ├── OptionsPagesMixin.java              # Injects Distant Adventures category into Video Settings
    ├── ScreenPhotoModeMixin.java           # Adds "Show LODs: ON/OFF" button to Photo Mode
    ├── MinecraftMixin.java                 # World teardown & 4-stage LoadingScreenRenderer bootstrap
    ├── ChunkMixin.java                     # Live chunk load/unload & debounced block edit hooks
    ├── HudIngameMixin.java                 # F6 in-game toggle hotkey
    ├── BlockModelFluidMixin.java           # Culls stray vanilla fluid side walls against Ice/Perma-Ice
    ├── RenderGlobalAccessor.java           # Accessor for toroidal chunkRenderers grid
    └── ChunkRendererAccessor.java          # Accessor for ChunkRenderer pos & compiled status
```

---

## Distant Horizons Attribution & Code Provenance

**Credit:** Huge respect and credit to **James Seibel** and the contributors of **[Distant Horizons](https://gitlab.com/distant-horizons-team/distant-horizons)** (licensed under **GPLv3**), whose open-source Minecraft LOD architecture pioneered many of the data modeling and meshing techniques that make modern Minecraft LOD rendering possible.

### Clean-Room Status (No Copied Code)

- **Zero verbatim code, classes, or shaders were copied from Distant Horizons** into Distant Adventures.
- Distant Horizons targets modern Minecraft (`1.16`–`1.21+`) on Fabric/Forge/NeoForge with its own multi-threaded SQLite/LZMA database and modern Minecraft rendering pipeline. Distant Adventures is written from scratch for **Better Than Adventure! 8.0.1** (a Beta 1.7.3 derivative with a custom OpenGL 4.1 Core `GLRenderer`, `BlockModelDispatcher`, Dragonfly JSON models, and `TextureRegistry.worldAtlas`).
- During development, the open-source Distant Horizons codebase was studied strictly as an **architectural reference** to understand why early 2.5D heightfield prototypes suffered from overhang curtains, mipmap seam bleed, and water artifacts.

### Explicit Map of Distant Horizons-Inspired Concepts vs. Original Implementations

| Area | Distant Horizons Concept Studied | Clean-Room Implementation in Distant Adventures |
|---|---|---|
| **3D Column Data Model** | Vertical run-length-encoded (RLE) multi-span column representation (`FullDataPointUtil` / `ColumnRenderSource`) instead of a flat 2.5D heightmap. | [`LodChunk.java`](src/main/java/turniplabs/distantadventures/lod/LodChunk.java): Custom 64-bit bit-packed vertical RLE spans (`blockId:14`, `meta:8`, `minY:8`, `maxY:8`, `skyLight:4`, `blockLight:4`, `flags:2`, `renderType:2`) tailored to BTA 8.0.1 `ChunkSection` and `.mcr` `ChunkReader` formats. |
| **Overhang & Concavity Meshing** | Single-pass top-to-bottom neighbor interval subtraction (`ColumnBox`) and 6-direction greedy quad merging. | [`LodRegion.java`](src/main/java/turniplabs/distantadventures/lod/LodRegion.java): Clean-room interval subtraction across 1-block cross-region halos, 2D greedy top meshing + zero-GC 1D `RunMerger` for undersides and all 4 cardinal walls, plus separate `loadedChunkMask` & `loadedTranslucentMask`. |
| **LOD Downsampling & Cave Culling** | Air/water-immune dominant surface voting during downsampling and subterranean cave-culling heuristics (`FullDataToRenderDataTransformer`). | [`LodRegion.java`](src/main/java/turniplabs/distantadventures/lod/LodRegion.java) (Step 2 / Step 4 surface voting) and [`LodChunk.java`](src/main/java/turniplabs/distantadventures/lod/LodChunk.java) (subterranean cavity cutoff & procedural skylight pass). |
| **Dynamic Block Texture Registry** | Dynamically resolving arbitrary block states at runtime instead of maintaining a hardcoded material list (`BlockRenderRegistry`). | [`BlockTextureRegistry.java`](src/main/java/turniplabs/distantadventures/lod/texture/BlockTextureRegistry.java): Extracts TOP/BOTTOM/SIDE UVs from BTA's `BlockModelDispatcher` & Dragonfly JSON models into a `4×4096 RGBA32F` GPU LUT texture with 32-bit O(1) property bitmasks and `FLAG_TINT_NON_TOP` for snow-topped leaves. |
| **Atlas `textureGrad` & Face Shading** | Continuous normal-oriented face UVs with explicit derivatives (`textureGrad`) to prevent mipmap blur on greedy quads, plus directional & AO shading. | [`LodSolidShader.java`](src/main/java/turniplabs/distantadventures/lod/shader/LodSolidShader.java): GLSL 410 Core shader written from scratch with dual compilation (Standard + Early-Z Fast Opaque), `texelFetch(uBlockLut, ...)`, live BTA `uLightMap`, 64-bit loaded-chunk culling, and sea-level rise/sink discard. |
| **Calm Textured Ocean Water** | Sampling authentic still water & ice textures within ~32 chunks with no synthetic wave ripples, fading smoothly into calm planar water at range. | [`LodWaterShader.java`](src/main/java/turniplabs/distantadventures/lod/shader/LodWaterShader.java): Clean-room GLSL 410 Core shader adding original Glacier Voronoi snow-floe evaluation, pre-sky vertical wall mode, and coherent 3D eye-space fog. |
| **Optical Zoom Detail Scaling** | Scaling LOD detail distance thresholds by camera FOV magnification when zooming (`LodQuadTree.java`). | [`WorldRendererMixin.java`](src/main/java/turniplabs/distantadventures/mixin/WorldRendererMixin.java) & [`LodManager.java`](src/main/java/turniplabs/distantadventures/lod/LodManager.java): Measures BTA's `C`-key `tan(baseFov/2) / tan(zoomedFov/2)` magnification and scales LOD step thresholds + shader subsampling range. |
| **Regional Persistent Cache w/ Provenance** | Per-region binary disk caching with string block palettes and provenance protecting real chunks from generated data. | [`LodDiskCache.java`](src/main/java/turniplabs/distantadventures/lod/storage/LodDiskCache.java): Clean-room atomic GZIP v21 binary format (`r.<rx>.<rz>.lod`) with `Blocks.keyToIdMap` string palettes and 64-bit `realChunkMask`. |

### Original Systems Unique to Distant Adventures (Not Inspired by Distant Horizons)

- **Multiplane 2D Cutout Horizon Rings** (`MultiplaneLodRenderer`, `MultiplaneLodShader`): Full-granularity cylindrical terrain silhouettes, continuous GPU `0%`–`100%` distance height-boost slider, simultaneous dive-and-rise carousel animations, and per-texel 5-material rugged borders.
- **World-Anchored CDLOD Low-Poly Horizon** (`LowPolyTriangleLodRenderer`, `LowPolyTriangleLodShader`): Clean-room implementation of Filip Strugar's (2009) CDLOD continuous vertex geomorphing quadtree with `uEdgeCoarseMask` crack locking, 7 density tiers (`4×4`–`64×64`), and `uVoxelReadyTex` dive-and-rise synchronization.
- **Instanced 2D Billboard Sapling Trees** (`BillboardTreeLodShader`): Camera-facing pixel-art sapling forests across both Low-Poly hills and Multiplane mountain slopes/crests using live resource pack sapling textures.
- **3D Ocean Prism & Pre-Sky Celestial-Occluding Wall** (`FlatOceanLodRenderer`, `WorldRendererMixin`): Adaptive camera-centered ocean transition wall rendered before `RenderGlobal.renderSky` with `[1.0, 1.0]` sky depth mapping so the sun, moon, and stars never shine beneath the horizon.
- **BTA-Specific Worldgen Synthesis** (`ProceduralLodGenerator`, `ProceduralTreeSynthesizer`): Replicates BTA 8.0.1's `IceFloeLargeFeature` Glacier Voronoi snow sheets, geological rock strata provinces, and 11 BTA tree species (34 procedural 3D silhouettes including Thorn Trees, Cherry, Eucalyptus, Palm, Cacao, and Giant Rainforest trees).
- **Interactive 9-Slice Radial LOD Distance Graph UI** (`LodDistanceGraphComponent`), **BTA Weather-Synced Dynamic Fog** (`FogManagerMixin`), and **Isometric Photo Mode LOD Integration** (`ScreenPhotoModeMixin`, `WorldRendererMixin`, `FogManagerMixin`).

---

## Building from Source

Requires **Java 17** (and Gradle wrapper `./gradlew`):

```bash
./gradlew build -x test
```

The compiled mod JAR is produced at:

```
build/libs/distantadventures-0.1.0+8.0.1.jar
```

Copy the built JAR into your BTA 8.0.1 Babric instance's `mods/` directory to test in-game.

---

## License

This repository carries [`LICENSE`](LICENSE) (CC0 1.0 Universal, inherited from the Turnip Labs BTA Example Mod template; `fabric.mod.json` declares MIT). **Distant Horizons** is a separate project by James Seibel and contributors licensed under **GPLv3** — no code from Distant Horizons is included in this repository.
