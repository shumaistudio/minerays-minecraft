# MineRays

English | [日本語](README.ja.md)

A ray tracing mod for Minecraft 26.3 (Fabric) that **does not use shader packs**.
It traces rays on the CPU, computes light and shadow for each pixel of the block textures, and overlays the result on the world.

<p align="center"><img src="src/main/resources/assets/minerays/icon.png" width="360" alt="MineRays"></p>

## Features

- **Light and shadow**: direct light and shadows from the sun, moon and light blocks, with per-source colors
- **Dawn and dusk**: sunlight turns orange when the sun is low
- **Stained glass**: light passing through glass is tinted
- **Texture-based occlusion**: nearby, light passes through transparent texture pixels
- **Reflections**: blocks, sky and entities are mirrored on water and metals
- **Entity shadows**: based on the meshes of the render models
- **PBR**: supports LabPBR `_n` / `_s` maps
- **Distance-based LOD**: face detail and ray counts scale with distance
- **Photo mode**: renders every visible face at near quality and saves a screenshot
- **Languages**: English and Japanese

![Scenes](src/main/resources/assets/minerays/textures/gui/bg0.png)

## Requirements

| Item | Version |
|---|---|
| Minecraft | 26.3 |
| Fabric Loader | 0.19.5 or later |
| Fabric API | build for 26.3 |
| Java | 25 |

## Installation

1. Install Fabric Loader.
2. Put Fabric API and `minerays-1.0.0.jar` into your `mods` folder.

This is a client-side mod; servers do not need it.

## Usage

| Input | Action |
|---|---|
| `J` | Open settings (also available from the game's Options screen) |
| `K` | Photo mode; saves to `screenshots` (hold still while it renders) |
| `/minerays config` | Open settings |
| `/minerays toggle` | Turn on / off |
| `/minerays photo` | Photo mode |
| `/minerays reload` | Reload settings and textures |
| `/minerays stats` | Show computation status |

## Settings

You can tune each distance band (near, medium, far, farthest) and the general options in the settings screen.
Presets (Light / Standard / Quality) are included. Settings are saved to `config/minerays.json`.

| Band (Standard) | Distance | Face detail | Reflections |
|---|---|---|---|
| Near | up to 10 blocks | 16x16 | yes |
| Medium | up to 20 blocks | 8x8 | yes |
| Far | up to 32 blocks | 4x4 | no |
| Farthest | beyond, up to render distance | 1x1 | no |

## Performance tips

Everything is computed on the CPU, so it can be heavy on some machines. Try these in order:

1. Lower the render distance
2. Choose the "Light" preset
3. Reduce the near distance and face detail
4. Reduce the "Texture test" distance
5. Adjust the number of threads

## Building

Requires JDK 25 and Gradle 9.6 or later.

```sh
gradle build
```

The jar is written to `build/libs/`.

## Limitations

- Overlays apply mainly to opaque cubes, leaves and water (stairs and plants only cast shadows)
- Entity wool, armor and held items are not included in shadows or reflections
- Players appear with the default skin in reflections
- Not intended for use with shader loaders such as Iris
