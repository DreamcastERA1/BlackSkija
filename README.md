# BlackSkija

[![JitPack](https://jitpack.io/v/DreamcastERA1/BlackSkija.svg)](https://jitpack.io/#DreamcastERA1/BlackSkija)

### I totally didn't make readme with AI. Totally.

GPU-accelerated UI rendering for Minecraft (Fabric), powered by [Skija](https://github.com/HumbleUI/Skija)
(the JVM bindings to Google's [Skia](https://skia.org/)). BlackSkija draws your UI onto a
Skija `Canvas` and composites the result over Minecraft's frame — on **Vulkan** or OpenGL —
so you get anti-aliased shapes, gradients, blur, drop shadows, and rich text without fighting
`blaze3d`.

> **Client-side mod / library.** BlackSkija is meant to be used as a dependency by other
> mods that want a real 2D graphics API for their screens and overlays.

## Features

- **Anti-aliased 2D** — rects, rounded / half-rounded rects, circles, lines, polygons with
  rounded corners, multi-stop gradients, Gaussian drop shadows, clipping, transforms, per-call
  alpha.
- **Shaders** — fill any rounded rect with your own SkSL (`shaderRect`), uniforms by name,
  compiled once and cached.
- **Vectors and animation** — SVG path data drawn in your own color (an icon set needs no PNGs),
  whole SVG documents scaled into a box, animated GIF / WebP a frame at a time, and Lottie
  rendered by Skia itself.
- **Video** — any format FFmpeg plays (MP4, WebM, MKV; H.264, HEVC, VP9, AV1), decoded off the render
  thread with hardware decoding where available, from a file, bytes, a resource pack or an http(s) URL.
  Video only, no audio.
- **Rich text** — Skija's paragraph engine: glyph fallback, measuring, word-wrap, gradient
  fill, and shadow. Bundled JetBrains Mono default; register your own fonts by family name.
- **Minecraft textures, resource-pack aware** — draw live MC textures, atlas sprites, and
  rendered `ItemStack`s by *borrowing* their GPU handle (no CPU copy). Reflects the active
  resource pack and item NBT/components.
- **Vulkan *and* OpenGL** — on `26.4`, `26.3` and `26.2`, composites over `blaze3d` on either backend, with a
  0-latency path on Vulkan.
  Gracefully disables on a GPU API it can't adapt. Most Skija/NanoVG UI mods are GL-only.
- **Immediate-mode** — call from any render-thread hook, no begin/end; an idle frame costs nothing.
- **Built for heavy frames** — a `SkijaShape` is geometry built once and drawn in one call (a
  thousand wires, one draw), and a `SkijaLayer` records a whole run of drawing once and replays it
  until it changes - panned or zoomed, still sharp, still one op.
- **Correct depth** — draws issued from a HUD hook composite *below* screens, the pause menu and the
  resource-pack overlay; draws issued afterwards go on top of everything Minecraft drew this frame,
  its text included. No HUD bleeding over open menus.

## Requirements

BlackSkija builds for three Minecraft versions from one source tree — a shared core plus a thin
per-version layer. Pick the artifact matching your target.

|                        | `26.4`                    | `26.3`                    | `26.2`                    |
|------------------------|---------------------------|---------------------------|---------------------------|
| GPU backends           | Vulkan + OpenGL           | Vulkan + OpenGL           | Vulkan + OpenGL           |
| Fabric API             | `0.169.4+26.4`            | `0.166.2+26.3`            | `0.161.0+26.2`            |
| Fabric Loader          | `>= 0.20.1`               | `>= 0.20.1`               | `>= 0.20.1`               |
| Fabric Language Kotlin | `>= 1.14.2+kotlin.2.4.21` | `>= 1.14.2+kotlin.2.4.21` | `>= 1.14.2+kotlin.2.4.21` |
| Java                   | 25                        | 25                        | 25                        |

The Skija native library is **not** bundled in the jar — it is downloaded at runtime and
verified against an SHA-256 manifest generated at build time, so only the small `skija-shared`
classes ship inside the mod. FFmpeg for `SkijaVideo` works the same way: bytedeco's official LGPL
build (`org.bytedeco:ffmpeg`, about 20-30 MB) is fetched from Maven Central the first time a video
opens, never at startup.

## Adding the dependency

Released per Minecraft version via [JitPack](https://jitpack.io/#DreamcastERA1/BlackSkija) —
one artifact per version:

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    // 26.4 (Vulkan + OpenGL)
    implementation("com.github.DreamcastERA1.BlackSkija:blackskija-26.4:{version}")
    // …or 26.3 (Vulkan + OpenGL)
    // implementation("com.github.DreamcastERA1.BlackSkija:blackskija-26.3:{version}")
    // …or 26.2 (Vulkan + OpenGL)
    // implementation("com.github.DreamcastERA1.BlackSkija:blackskija-26.2:{version}")
}
```

> Since BlackSkija became a multi-module build, the group gained the repository suffix
> (`com.github.DreamcastERA1.BlackSkija`) and the artifact is version-specific
> (`blackskija-<mc>`) — the old single `com.github.DreamcastERA1:BlackSkija` coordinate no
> longer resolves. Check the JitPack page for the exact coordinates of a given release.

The public API (`org.blackaddons.blackskija.api`) exposes Skija types directly, so
`skija-shared` comes in transitively on your compile classpath.

## Quick start

Subclass `SkijaScreen` and draw with the `Skija` API in gui-scaled coordinates:

```kotlin
import net.minecraft.network.chat.Component
import org.blackaddons.blackskija.api.Gradient
import org.blackaddons.blackskija.api.Skija
import org.blackaddons.blackskija.api.draw.SkijaText
import org.blackaddons.blackskija.api.screen.SkijaScreen
import java.awt.Color

class MyScreen : SkijaScreen(Component.literal("My Screen")) {
    override fun draw() {
        Skija.dropShadow(40, 40, 320, 200, 26, 2, 16, Color(0, 0, 0, 150))
        Skija.gradientRect(40, 40, 320, 200, Color(30, 33, 43), Color(18, 19, 24), Gradient.TOP_BOTTOM, 14)
        Skija.hollowRect(40, 40, 320, 200, 1.5, Color(90, 130, 255, 200), 14)
        SkijaText.drawGradient("Hello, Skija", 56, 56, Color(90, 130, 255), Color(150, 205, 255), 15f)
    }
}
```

Open it like any Minecraft screen (`Minecraft.getInstance().setScreenAndShow(MyScreen())`). The
world keeps rendering behind it; ESC closes it.

## HUD / drawing from anywhere

`Skija` is immediate-mode: call it from **any** render-thread hook (a HUD callback, several
independent modules, your own overlay) — no begin/end, no frame to manage. Each call is
queued and composited once per frame; an idle frame with no calls costs nothing.

```kotlin
// e.g., from a per-frame HUD hook — call as often as you like, from as many places as you like
Skija.rect(8, 8, 132, 22, Color(0, 0, 0, 160), 6)
SkijaText.draw("FPS: ${currentFps()}", 16, 14, Color.WHITE, 10f)
```

> All calls (drawing *and* measuring like `SkijaText.width`) are **render-thread only** — they
> touch native Skija objects shared with the frame flush.

There's no `enable` to flip and no single render slot to share: every source just draws, and
order follows call order within the frame. (`SkijaScreen`/`SkijaOverlay.content` is simply
a convenience for one managed source — screens compose on top of HUD.)

API surface lives under `org.blackaddons.blackskija.api`:

- `Skija` — shapes, rects, circles, gradients, shadows, clipping, transforms, alpha, cached layers
- `SkijaShape` / `ShapeBuilder` — reusable geometry: lines, curves, rects and rounded polygons as one path
- `SkijaLayer` — a recorded run of drawing, replayed until invalidated
- `SkijaProfiler` — opt-in CPU/GPU timings for queued drawing ranges
- `Gradient` — gradient direction helpers
- `SkijaFonts` — custom font registration
- `draw.SkijaText` — text: alignment, shadow, gradient, word-wrap
- `draw.SkijaImages` — images, animated pictures, and Minecraft sprites/atlases
- `draw.SkijaVectors` — SVG path data (icons) and whole SVG documents
- `draw.SkijaLottie` — Lottie animations
- `draw.SkijaAnimation` — a frame of an animated picture, decoded on demand
- `draw.SkijaVideo` — video playback (MP4/WebM/MKV, H.264/HEVC/VP9/AV1, ...) from a file, bytes, a resource or a URL
- `draw.SkijaItems` — rendering `ItemStack`s into the canvas
- `screen.SkijaScreen` — base class for a Skija-drawn Minecraft screen
- `screen.SkijaOverlay` — enable / route the single managed overlay source

See `org.blackaddons.blackskija.demo.SkijaDemo` for a full showcase.

## How it works

BlackSkija renders your draw calls into an off-screen texture it owns, then hands Minecraft the
finished texture to blit alongside the GUI. It never draws into MC's in-flight frame — which is
what lets it work on **Vulkan**, where you can't co-record into someone else's command buffer
(GL-only renderers rely on exactly that).

The catch with an off-screen texture is ordering our write before MC reads it. On OpenGL the
command stream is already ordered. On Vulkan, BlackSkija submits a small `vkCmdPipelineBarrier`
onto MC's shared graphics queue between its own submit and MC's blit — same-queue submission
order turns that into a write->read dependency with no CPU stall, so the overlay lands the **same
frame** (0 latency). The GPU backend is detected at runtime; on a GPU API it can't adapt the
overlay simply stays disabled.

A frame that queues exactly what the last drawn frame did - same calls, same arguments, same
images, shapes and layers - is not drawn again: the buffers still hold it, so BlackSkija only
registers the blits, with no replay, flush, submit or barrier (and on OpenGL no state snapshot).
Items, entities, `blurRect`, videos and images wrapped around Minecraft textures can change without
a call changing, so a frame holding any of them is always drawn. The same goes for anything you
mutate in place between frames, such as a `Path` you `reset()`: draw a new object instead.

To check that reuse works, start the client with the JVM flag `-Dblackskija.frameStats=true` (this
repo's own run tasks forward any `-Dblackskija.*` given to Gradle). Every five seconds the log shows:

```
BlackSkija frames: 640 drawn (12 always redrawn: ...), 5100 reused, 30 without Skija work; composite CPU 18 us/frame
```

- **drawn**: frames replayed, flushed and submitted.
- **always redrawn**: drawn frames that held items, entities, Minecraft textures, video or blur, so they
  could never be reused. A high share means one of those is on screen.
- **reused**: frames blitted again with no GPU work.
- **without Skija work**: frames with nothing queued.
- **composite CPU**: the compositor's own time per frame, not counting the time spent queueing draws.

It is off by default and costs one boolean check per frame.

The Skija native (~11 MB) isn't in the jar — it's downloaded once at startup from Maven Central
into a version-keyed cache, verified against an SHA-256 manifest baked at build time, and loaded
via the `skija.library.path` system property. Offline with a warm cache works; offline with an
empty cache leaves the overlay disabled until an online launch (never crashes).

## Shapes: build once, draw in one call

Anything drawn every frame but changing rarely - a node graph's wires, a map outline, a grid - should
be a `SkijaShape`. Built per frame, it costs a native call per segment and Skia tessellates it again
every time; kept, it is one draw, and Skia caches its tessellation against the path.

```kotlin
val wires: SkijaShape = Skija.shape {
    for (w in graph.wires) {
        moveTo(w.x0, w.y0)
        cubicTo(w.c1x, w.c1y, w.c2x, w.c2y, w.x1, w.y1)
    }
    rect(0f, 0f, 400f, 300f)                            // boxes and rounded polygons too
}

Skija.strokeShape(wires, 2, Color.WHITE)                // every frame: one draw for all of them
Skija.strokeShape(wires, 0, Color.WHITE)                // thickness 0: a one-pixel hairline at any zoom
Skija.fillShape(boxes, Color.GRAY)

Skija.deleteShape(wires)                                // when its geometry is stale
```

A shape draws in the current transform, so one built in world units serves every pan and zoom.
`deleteShape` is deferred to the end of the frame, so draws already queued stay valid.

## Cached layers: record once, replay until it changes

A `SkijaLayer` records everything its content draws into a Skia picture, and replays that picture on
later frames **without running the content at all** - however many calls it made, a current layer
costs one queued op.

```kotlin
private val graphLayer = SkijaLayer()

fun draw() {
    if (graphChanged) graphLayer.invalidate()           // the next draw records it again
    Skija.push()
    Skija.translate(-camera.x * camera.zoom, -camera.y * camera.zoom)
    Skija.scale(camera.zoom, camera.zoom)
    Skija.layer(graphLayer, region.x, region.y, region.w, region.h) {   // runs only when stale
        drawEveryNodeAndWire()
    }
    Skija.pop()
}
```

The recording is resolution-independent and relative to the transform it was drawn under, so a pan
or a zoom just replays it under a new transform - still sharp, nothing re-recorded. The box bounds
the content: Skia skips the replay when it is off screen. What a layer holds is what its content drew
when it was recorded: the global alpha where it is *drawn* still applies, animated content freezes,
items and entities are refused, and images wrapped around Minecraft textures must stay out (both
borrow textures for one frame). `clear()` frees the recording when you are done.

## Migrating from 2.x

3.0.0 replaces the polygon handle with general shapes:

| 2.x | 3.0.0 |
|---|---|
| `Skija.createPolygon(points, corner)` | `Skija.shape { polygon(points, corner) }` |
| `Skija.polygon(path, color)` | `Skija.fillShape(shape, color)` |
| `Skija.deletePolygon(path)` | `Skija.deleteShape(shape)` |
| `PolygonPath` | `SkijaShape` |

`Skija.polygon(points, color, corner)` and `Skija.hollowPolygon(...)`, which build on every call,
are unchanged.

## Building

One Gradle build, one module per Minecraft version (`:platform:26.4`, `:platform:26.3`, `:platform:26.2`), all
sharing `platform/shared`. 26.x ships deobfuscated, so the plain `jar` is the final artifact — no
remap step.

```bash
./gradlew build                     # every platform → platform/<mc>/build/libs/
./gradlew :platform:26.4:build      # just one platform
./gradlew publishToMavenLocal       # what JitPack runs

# dev clients (each launches the built-in showcase)
./gradlew :platform:26.4:runClientVulkan
./gradlew :platform:26.4:runClientOpenGl
./gradlew :platform:26.3:runClientVulkan
./gradlew :platform:26.3:runClientOpenGl
./gradlew :platform:26.2:runClientVulkan
./gradlew :platform:26.2:runClientOpenGl
```

## License

[MIT](LICENSE.txt) © BlackAddons Team
