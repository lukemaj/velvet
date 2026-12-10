# Third-Party Notices and Corresponding Source

Velvet is free software licensed under the GNU General Public License v3.0 (GPL-3.0). See [LICENSE](LICENSE) for the full license text. Standalone APKs bundle `LICENSE`, `THIRD_PARTY_NOTICES.md`, `LGPL-2.1.txt`, `APACHE-2.0.txt`, `MPL-2.0.txt`, and `FONTS-OFL.txt` under `assets/licenses/`.

## Bundled native libraries and GPL-3.0 / LGPL corresponding source

Velvet bundles the following native libraries inside `com.velvet.tv` (`armeabi-v7a` and `arm64-v8a`):

| Library | Artifact / Version | License | Corresponding source |
| --- | --- | --- | --- |
| `libffmpegJNI.so` | `org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1` | GNU General Public License v3.0 (wrapper, [LICENSE](LICENSE)) and FFmpeg LGPL v2.1 or later ([licenses/LGPL-2.1.txt](licenses/LGPL-2.1.txt)) | Wrapper and build scripts: https://github.com/jellyfin/jellyfin-androidx-media/tree/v1.9.0+1 (commit `af9ee4e26b2045e3ea6f2ebf4a18ac8ebfeae396`). Bundled FFmpeg (`release/6.0`): https://git.ffmpeg.org/ffmpeg.git (commit `37c90f55d8b6c3948c79449b04755527b4ae1351`). Bundled Media3 (`1.9.0`): https://github.com/androidx/media/tree/7cc1056f840ce226598d3b990d4a6f7cd17e2831. |
| `libandroidx.graphics.path.so` | `androidx.graphics:graphics-path:1.0.1` | Apache License 2.0 ([licenses/APACHE-2.0.txt](licenses/APACHE-2.0.txt)) | https://android.googlesource.com/platform/frameworks/support |

## Runtime libraries (resolved release APK versions)

| Component | Version | License | Source |
| --- | --- | --- | --- |
| AndroidX Media3 (`media3-common`, `media3-container`, `media3-database`, `media3-datasource`, `media3-datasource-okhttp`, `media3-decoder`, `media3-exoplayer`, `media3-extractor`, `media3-ui`) | `1.9.0` | Apache License 2.0 | https://github.com/androidx/media |
| Jetpack Compose (`ui`, `foundation`, `animation`, `runtime`, BOM `2024.12.01`) | `1.7.6` | Apache License 2.0 | https://android.googlesource.com/platform/frameworks/support |
| AndroidX support libraries | Activity `1.9.3`, Annotation `1.9.1`, Annotation Experimental `1.4.1`, AppCompat Resources `1.7.0`, Arch Core (`core-common`, `core-runtime`) `2.2.0`, Autofill `1.0.0`, Collection `1.4.4`, Concurrent Futures `1.1.0`, Core `1.13.1`, CustomView (`customview`, `customview-poolingcontainer`) `1.0.0`, Emoji2 `1.3.0`, ExifInterface `1.3.7`, Graphics Path `1.0.1`, Interpolator `1.0.0`, Lifecycle `2.8.7`, ProfileInstaller `1.4.1`, RecyclerView `1.3.0`, Room `2.6.1`, SavedState `1.2.1`, SQLite `2.4.0`, Startup `1.1.1`, Tracing `1.0.0`, TV Provider `1.0.0`, VectorDrawable (`vectordrawable`, `vectordrawable-animated`) `1.1.0`, VersionedParcelable `1.1.1` | Apache License 2.0 | https://android.googlesource.com/platform/frameworks/support |
| Accompanist DrawablePainter (`accompanist-drawablepainter`) | `0.36.0` | Apache License 2.0 | https://github.com/google/accompanist |
| Guava (`guava`, `failureaccess`) | `33.3.1-android`, `1.0.2` | Apache License 2.0 | https://github.com/google/guava |
| Kotlin standard library and JetBrains annotations | `2.1.0`, `23.0.0` | Apache License 2.0 | https://github.com/JetBrains/kotlin |
| `kotlinx-coroutines` (`core`, `android`) | `1.9.0` | Apache License 2.0 | https://github.com/Kotlin/kotlinx.coroutines |
| `kotlinx-serialization-json` (`core`, `json`) | `1.7.3` | Apache License 2.0 | https://github.com/Kotlin/kotlinx.serialization |
| Coil (`coil`, `coil-compose`, `coil-network-okhttp`) | `3.0.4` | Apache License 2.0 | https://github.com/coil-kt/coil |
| OkHttp (`okhttp`) and Okio (`okio`) | `4.12.0`, `3.9.1` | Apache License 2.0 ([licenses/APACHE-2.0.txt](licenses/APACHE-2.0.txt)) | https://github.com/square/okhttp · https://github.com/square/okio |
| Public Suffix List (`okhttp3/internal/publicsuffix/publicsuffixes.gz`, bundled via OkHttp `4.12.0`) | Bundled with OkHttp `4.12.0` | Mozilla Public License 2.0 ([licenses/MPL-2.0.txt](licenses/MPL-2.0.txt)) | https://publicsuffix.org/list/public_suffix_list.dat |

## Bundled fonts

Fonts bundled in `ui/src/main/res/font` (`inter.ttf`, `fraunces.ttf`, `bebas_neue.ttf`, `unbounded.ttf`, `plus_jakarta_sans.ttf`) are Latin subsets of upstream Google Fonts licensed under the SIL Open Font License 1.1. Full copyright lines and license text live in [ui/licenses/FONTS-OFL.txt](ui/licenses/FONTS-OFL.txt).

## Protocol and design references

- Stremio remote streaming server and addon protocol interoperability follows public Stremio specifications and the MIT-licensed `Stremio/stremio-core` repository (https://github.com/Stremio/stremio-core).
- Smart audio/subtitle track ranking incorporates ideas from the GPL-3.0 `allecsc/Stremio-Kai` project (https://github.com/allecsc/Stremio-Kai).
- No code is copied from GPL-2.0-only or AGPL-3.0 projects.

## Service attributions and non-affiliation

- Velvet is not affiliated with, endorsed by, or sponsored by Stremio, Trakt, MDBList, TMDB, IntroDB, TheIntroDB, or AniSkip. Velvet bundles no media content and ships no third-party API keys in public APKs.
- TMDB: Optional. Cast photos, roles, and guest stars use your own TMDB API key; Velvet ships no TMDB API key. This product uses the TMDB API but is not endorsed or certified by TMDB.
