# Third-party notices

The plugin (`Zarr_Reader_SWT.jar`, packages `zarrswt` and `tiffswt`) is licensed under the
Eclipse Public License 2.0 (see `LICENSE`). It contains no third-party code.

The release zip also contains, in `plugins/jars`, zarr-java and the libraries it needs. They are
unmodified jars from Maven Central under their own licenses; each jar contains its license
files (`META-INF`). None of them is under a copyleft license (GPL, LGPL).

| Library | Version | License |
|---|---|---|
| zarr-java (dev.zarr) | 0.6.0 | MIT |
| blosc-java (includes the native c-blosc library) | 0.3-1.21.6 | MIT (c-blosc: BSD-3-Clause) |
| zstd-jni (includes the native Zstandard library) | 1.5.5-7 | BSD-2-Clause (Zstandard: BSD-3-Clause) |
| netCDF-Java cdm-core, udunits, httpservices (UCAR/Unidata) | 5.9.1 | BSD-3-Clause (with permissive notices of NOAA/ERDDAP, EDAL, Cohort) |
| Jackson annotations, core, databind, datatype-jdk8 | 2.21 | Apache-2.0 |
| Guava, failureaccess, listenablefuture | 33.4.8 | Apache-2.0 |
| Apache Commons Codec, Compress, IO, Lang3, Logging, Math3 | various | Apache-2.0 |
| Apache HttpClient, HttpCore, HttpMime | 4.5.13 / 4.4.13 | Apache-2.0 |
| OkHttp, Okio | 4.12.0 / 3.6.0 | Apache-2.0 |
| Kotlin standard library | 1.8.21 / 1.9.10 | Apache-2.0 |
| Joda-Time | 2.12.7 | Apache-2.0 |
| JCommander | 1.78 | Apache-2.0 |
| JetBrains annotations, Error Prone annotations, J2ObjC annotations, JSpecify, JSR-305 | various | Apache-2.0 |
| Protocol Buffers (protobuf-java) | 4.31.1 | BSD-3-Clause |
| RE2/J | 1.3 | Go License (BSD-3-Clause style) |
| JDOM 2 | 2.0.6.1 | JDOM License (Apache style, BSD-like) |
| SLF4J API | 2.0.17 | MIT |

Not included: SWTImageJ and SWT (EPL-2.0), which the plugin runs in; the AWS S3 SDK and the
zarr-java command line tool (left out of the build).

The TIFF reader is an independent implementation. Format details (NDPI 64-bit offsets, Philips
image sizes, the SVS thumbnail rule) follow the published behavior of tifffile (BSD-3-Clause)
and OpenSlide (LGPL-2.1); no code of either was copied.
