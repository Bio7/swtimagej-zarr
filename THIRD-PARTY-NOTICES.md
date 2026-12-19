# Third-party notices

The plugin (`Zarr_Reader_SWT.jar`, packages `zarrswt`, `tiffswt` and `fitsswt`) is licensed under the
Eclipse Public License 2.0 (see `LICENSE`). It contains no third-party code.

The release zip also contains, in `plugins/jars`, zarr-java and the libraries it needs. They are
unmodified jars from Maven Central under their own licenses. The license texts are in the folder
`licenses` (for the jars that do not carry them in `META-INF`) or in the jar itself (`META-INF`).
None of the libraries is under the GPL or LGPL.

| Library | Version | License | License text |
|---|---|---|---|
| zarr-java (dev.zarr) | 0.6.0 | MIT | `licenses/zarr-java-MIT.txt` |
| blosc-java (com.scalableminds) | 0.3-1.21.6 | MIT | `licenses/blosc-java-MIT.txt` |
| &nbsp;&nbsp;native c-blosc 1.21.6 in blosc-java | | BSD-3-Clause | `licenses/c-blosc-BSD-3-Clause.txt` |
| &nbsp;&nbsp;compiled into c-blosc: bitshuffle | | MIT | `licenses/bitshuffle-MIT.txt` |
| &nbsp;&nbsp;compiled into c-blosc: LZ4 | | BSD-2-Clause | `licenses/lz4-BSD-2-Clause.txt` |
| &nbsp;&nbsp;compiled into c-blosc: zlib | | Zlib | `licenses/zlib-Zlib.txt` |
| &nbsp;&nbsp;compiled into c-blosc: Zstandard | | BSD-3-Clause | `licenses/zstd-BSD-3-Clause.txt` |
| zstd-jni (com.github.luben) | 1.5.5-7 | BSD-2-Clause | `licenses/zstd-jni-BSD-2-Clause.txt` |
| &nbsp;&nbsp;native Zstandard 1.5.5 in zstd-jni | | BSD-3-Clause | `licenses/zstd-BSD-3-Clause.txt` |
| netCDF-Java cdm-core, udunits, httpservices (UCAR/Unidata) | 5.9.1 | BSD-3-Clause (with permissive notices of NOAA/ERDDAP, EDAL, Cohort) | in the jars |
| Jackson annotations, core, databind, datatype-jdk8 | 2.21 | Apache-2.0 (FastDoubleParser in jackson-core: MIT) | in the jars |
| Guava, failureaccess | 33.4.8 / 1.0.3 | Apache-2.0 | in the jars |
| listenablefuture (empty placeholder jar) | 9999.0 | Apache-2.0 | `licenses/Apache-2.0.txt` |
| Apache Commons Codec, Compress, IO, Lang3, Logging, Math3 | various | Apache-2.0 | in the jars |
| Apache HttpClient, HttpCore, HttpMime | 4.5.13 / 4.4.13 | Apache-2.0 | in the jars |
| OkHttp | 4.12.0 | Apache-2.0 | `licenses/Apache-2.0.txt` |
| &nbsp;&nbsp;Public Suffix List data in OkHttp (`publicsuffixes.gz`, unmodified) | | MPL-2.0 | `licenses/MPL-2.0.txt`; source: https://publicsuffix.org/list/ |
| Okio | 3.6.0 | Apache-2.0 | `licenses/Apache-2.0.txt` |
| Kotlin standard library | 1.8.21 / 1.9.10 | Apache-2.0 | `licenses/Apache-2.0.txt` |
| Joda-Time | 2.12.7 | Apache-2.0 | in the jar |
| JCommander | 1.78 | Apache-2.0 | `licenses/Apache-2.0.txt` |
| JetBrains annotations, Error Prone annotations, J2ObjC annotations, JSpecify, JSR-305 | various | Apache-2.0 | `licenses/Apache-2.0.txt` |
| Protocol Buffers (protobuf-java) | 4.31.1 | BSD-3-Clause | `licenses/protobuf-BSD-3-Clause.txt` |
| RE2/J | 1.3 | BSD-3-Clause (Go License) | `licenses/re2j-BSD-3-Clause.txt` |
| JDOM 2 | 2.0.6.1 | JDOM License (Apache style, BSD-like) | in the jar |
| SnakeYAML (org.yaml) | 2.3 | Apache-2.0 | `licenses/Apache-2.0.txt` |
| SLF4J API | 2.0.17 | MIT | in the jar |

The Public Suffix List in OkHttp is the only part under a copyleft license (MPL-2.0, file-level
copyleft). It is distributed unmodified inside the OkHttp jar; its source is available at the
address above. The MPL-2.0 is compatible with the EPL-2.0 for this use.

Not included: SWTImageJ and SWT (EPL-2.0), which the plugin runs in; the AWS S3 SDK and the
zarr-java command line tool (left out of the build).

The TIFF reader is an independent implementation. Format details (NDPI 64-bit offsets, Philips
image sizes, the SVS thumbnail rule) follow the published behavior of tifffile (BSD-3-Clause)
and OpenSlide (LGPL-2.1); no code of either was copied. The FITS reader is an independent
implementation of the FITS standard, the ASDF reader of the ASDF standard.
