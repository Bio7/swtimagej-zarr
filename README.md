# Zarr Reader (SWT)

Opens Zarr images in [SWTImageJ](https://github.com/Bio7/SWTImageJ): OME-Zarr multiscale
images (v0.4 in Zarr v2, v0.5 in Zarr v3, also in the bioformats2raw layout) and plain Zarr
v2/v3 arrays, from a folder, a zip file or an http(s) URL. It uses
[zarr-java](https://github.com/zarr-developers/zarr-java) (MIT).

Status: prototype.

## Features

- Choose a resolution level of a pyramid: level 0 is the full resolution, the dialog shows the
  size of every level.
- Open as an image in memory or as a **virtual stack**: the planes are read when they are shown,
  so images larger than the memory open at once.
- Axes t, c, z, y, x (from the OME axes, the Zarr v3 dimension names or the number of
  dimensions) become an ImageJ hyperstack.
- Calibration from the OME scale transformations (pixel size, z step, frame interval, units).
- OME channels: colors, labels and display ranges; several channels open as a composite image.
- Data types: uint8 → 8-bit, uint16 and int16 → 16-bit (int16 with the signed 16-bit
  calibration), other types → 32-bit float.
- Codecs of zarr-java: blosc, zstd, gzip, zlib, sharding and others. blosc and zstd include their
  native libraries for macOS (arm64, x86-64), Linux (arm64, x86-64) and Windows (x86-64).

## Pyramid view (planned)

`ZarrImage` is the pyramid model without a user interface. A pyramid viewer can use it:
- `levelFor(magnification)` chooses the level for the zoom;
- `readTile(level, t, c, z, tileX, tileY)` reads the visible chunks, cached in an LRU tile
  cache (256 MB).

The opened `ImagePlus` keeps the `ZarrImage` in the property `"ZarrImage"`.

## Menu commands

- File > Import > Zarr (SWT)... – a `.zarr` folder.
- File > Import > Zarr Zip (SWT)... – a zipped Zarr store.
- File > Import > Zarr URL (SWT)... – an http(s) address.

## Macros

```
call("zarrswt.Zarr_Reader.open", "/data/image.ome.zarr", "0", "true");  // location, level, virtual
```

With the command: `run("Zarr (SWT)...", "open=/data/image.ome.zarr level=1 virtual");`

## Build

Requires Java 21 and Maven. Copy `org.eclipse.swt.imagej_*.jar` from your SWTImageJ
installation (folder `plugins`) to `lib/org.eclipse.swt.imagej.jar`, then:

```
mvn package
```

Results:
- `target/Zarr_Reader_SWT.jar` – the plugin;
- `target/jars/` – zarr-java and its libraries (about 30 MB).

The AWS S3 SDK and the zarr-java command line tool are left out.

## Install

1. Copy `Zarr_Reader_SWT.jar` into the `plugins` folder of SWTImageJ.
2. Copy the jars of `target/jars/` into `plugins/jars`.
3. Restart SWTImageJ.

Or build and install in one step:

```
mvn package -Pinstall-into-swtimagej -Dswtimagej.plugins=/path/to/SWTImageJ/plugins
```

## Test data

`src/test/java/zarrswt/MakeTestData.java` writes three test images with zarr-java:
- an OME-Zarr v0.4 pyramid (blosc, uint16, 3 channels, 4 z);
- an OME-Zarr v0.5 pyramid (zstd, uint8, 16384 × 12288, 6 levels);
- a plain float32 array.

`ReadCheck.java` prints their levels and read times.

## License

Eclipse Public License 2.0 (see LICENSE). zarr-java: MIT. Its libraries have their own licenses
(Apache 2.0, BSD, MIT); the netCDF-Java `cdm-core` library has a BSD-3 style license.
