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
  calibration), other types → 32-bit float, or with the option **64-bit** float64, int32, uint32,
  int64 and uint64 → 64-bit (double), exact (see "64-bit images" below).
- Codecs of zarr-java: blosc, zstd, gzip, zlib, sharding and others. blosc and zstd include their
  native libraries for macOS (arm64, x86-64), Linux (arm64, x86-64) and Windows (x86-64).

## Pyramid view

With "Pyramid view" (File > Import) the image is an overview level in memory. When you zoom
in, the window shows the finer levels, loaded in the background (centre first). This needs
an SWTImageJ with the pyramid API (`ij.gui.ViewportProvider`, branch `develop`).
- Zoom: up to 4 times the full resolution, e.g. 6400% for an overview 16 times smaller.
- Status bar: the position in pixels of the full resolution and the value of the finest
  level loaded; `(1:4)` after the value means it is from a coarser level (still loading).
- Selections drawn zoomed in keep the finer positions: polygons, freehand and lines as in
  ImageJ; rectangles and ovals on a grid of the pixels shown (e.g. 1/16 overview pixel), also
  when moved or resized with the handles (not with Shift, Alt or the aspect-ratio lock).
  Measure (Pyramid), Extract and Analyze Particles (Pyramid) use these exact positions.
- Changing the image (a filter, a type conversion, crop etc.) turns the pyramid view off:
  the finer levels would no longer match. Its tiles are freed. Edit > Undo turns it on again.
  During the preview of a filter the overview is shown, so that the preview is visible.
- Macros that change pixels with `setPixel()` do not mark the image as changed: the pyramid
  view stays on.
- Navigator: zoomed in, a thumbnail of the whole image in the upper left corner shows the
  visible region (yellow); click or drag in it to move the view. Image > Zoom > Navigator...
  chooses where it is shown: off (ImageJ's zoom indicator), pyramid and large images (the
  default) or all images. The navigator is part of SWTImageJ (branch `develop`).

## Tested with real slides

With the OpenSlide test data (`RealSlideCheck`):
- Aperio SVS (CMU-1.svs, 46000 x 32914, CMU-1-Small-Region.svs), Hamamatsu NDPI and a generic tiled TIFF
  (CMU-1.tiff, 9 levels): pyramid view, Measure at full resolution (all columns equal to
  ImageJ, also RGB), Process Pyramid with Macro, Save As OME-Zarr Pyramid (about 80 MP/s,
  the converted pixels equal).
- Pixels compared with tifffile (libjpeg-turbo): Aperio (RGB JPEG) identical; YCbCr JPEG with
  subsampled chroma: the same luminance, the upsampled chroma of the Java JPEG decoder differs
  slightly (mean below 1.2 gray values; JPEG does not specify the upsampling).
- The thumbnail of an SVS file (in strips) is not a level, as in OpenSlide.
- Hamamatsu NDPI (CMU-1.ndpi, 51200 x 38144): a level is a single JPEG with restart markers;
  neighboring restart intervals are read as virtual tiles (as in OpenSlide). Pixels equal
  tifffile (at most 1 gray value from rounding of the color conversion); the same tests as above
  pass. NDPI files larger than 4 GB (64-bit offsets, as tifffile reads them; levels wider than
  65535 pixels, which JPEG cannot describe) are supported: Hamamatsu-1.ndpi (188160 x 101376,
  6.9 GB) identical to tifffile, including data beyond 4 GB. Not tested: NDPI with several
  focal planes (the first is read).
- Philips TIFF (Philips-3.tiff, 130852 x 100191, 3.3 GB BigTIFF) and CAMELYON16 normal_001.tif
  (97469 x 220452, written in the Philips format): the levels are stored with whole tiles, the
  image size and pixel size come from DICOM_PIXEL_SPACING in the XML description (as in tifffile).
  Sizes equal tifffile; luminance equal within the rounding of the color conversion (chroma as above).
- Hamamatsu NDPI OS-1.ndpi (122880 x 110592, 10 levels): pixels equal tifffile (at most 1).
- File > Open, drag and drop and IJ.openImage() open slides (.svs, .ndpi), tiled TIFF and BigTIFF
  with this reader when the plugin is installed (ImageJ's TIFF reader reads neither); OME-TIFF goes to
  Bio-Formats if a "Bio-Formats Importer" command is installed.
- Converted to OME-Zarr (lossless zstd) a JPEG slide needs about 6 to 7 times the space of the
  JPEG-compressed TIFF.

## Large stacks

OME-Zarr images with channels, slices and frames work with the pyramid view: the overview
level is opened as a hyperstack (virtual or in memory) and every plane shows its full
resolution when zoomed in. Tested with `StackCheck`: 8192 x 8192 x 2 channels x 40 slices
(uint16, 10.7 GB uncompressed) opens in 0.1 s; full-resolution values of random planes are
correct. The tiled TIFF reader reads only the first image of a file (one plane), so
multi-page TIFF stacks open as a single plane.

Pyramids reduced also in z (e.g. electron microscopy volumes) and volumes with chunks of
several planes (e.g. 64 x 64 x 64): opened as a virtual stack with the pyramid view, the image
has all planes of level 0 (each slice shows the plane of the overview level that contains it,
the detail is the exact plane); in memory it has the planes of its level. The planes of a
chunk depth are read together. Tested with a public volume streamed over https
(OpenOrganelle jrc_hela-2, 12000 x 1600 x 6368, Zarr v2, zstd, 6 levels, `RemoteStackCheck`):
opened in 3 s, a full-resolution view of a slice in 1 to 2.5 s; the values equal level 0 and
the chunks decoded independently (Python).

## Save as OME-Zarr pyramid

**File > Save As > OME-Zarr Pyramid...** writes the current image as an OME-Zarr 0.5 pyramid
(Zarr v3, zstd, chunks 256, 512 or 1024), and the result can be opened directly:
- all channels, slices and frames (axes t, c, z, y, x), the calibration (pixel size, z spacing,
  frame interval) and the channel colors, display ranges and labels;
- 8-bit, 16-bit (signed 16-bit as int16), 32-bit (float32), 64-bit (float64), and RGB as three channels;
- the levels below the full resolution are 2 x 2 means, down to about the chunk size;
- images, stacks and virtual stacks are written plane by plane in blocks;
- for a pyramid image (Zarr or tiled TIFF/SVS opened with the pyramid view), the source can
  be the full resolution: it is converted block by block without loading it (a 65536 x 65536
  8-bit pyramid in 18 s, a 16384 x 12288 RGB JPEG slide in 3 s).

Tested with `WriteCheck`: images saved and read again are identical (pixels, dimensions,
calibration, colors and ranges), conversions equal the source.

```
run("OME-Zarr Pyramid...", "save=/data/image.ome.zarr source=[Full resolution (pyramid level 0)] chunk=512 open");
```


`ZarrImage` and `TiffPyramid` read the tiles (`readTile(level, t, c, z, tileX, tileY)`),
cached in an LRU tile cache (256 MB per image). The opened `ImagePlus` keeps the `ZarrImage`
in the property `"ZarrImage"`.

## Tiled TIFF pyramids

An own reader for tiled and pyramidal TIFFs, without other libraries.

Supported:
- **Files:** classic TIFF and BigTIFF, in both byte orders.
- **Layout:** tiles or strips.
- **Pyramid levels**, found in either of two ways:
  - the SubIFDs of the first image (OME-TIFF);
  - the following images of the same aspect ratio (Aperio SVS and other slide scanners).
- **Compression:** none, LZW, Deflate and PackBits, each with the horizontal or floating-point predictor, and JPEG (with shared JPEG tables, YCbCr or RGB).
- **Pixels:** 8-bit, 16-bit (signed with an offset), 32 and 64-bit integer and float (as 32-bit
  float, or exact as 64-bit with the option 64-bit), and RGB.
- **Pixel size:** from OME-XML, the SVS `MPP` entry or the resolution tags.

Not supported yet:
- JPEG 2000 (some SVS files);
- separate colour planes;
- more than the first plane of a multi-page OME-TIFF.

The pyramid view works as for Zarr (see `TiledPyramid` and `PyramidView`).

**Large TIFFs without levels** (one image in strips or tiles, e.g. a print file of
55,000 x 58,000 pixels): when the image has more than 64 megapixels, the lower levels are
computed from it (`ComputedLevels`). Level k holds the means of 2^k x 2^k pixels (RGB per
channel).
- The coarser levels (the finest up to 256 MB, or 512 MB if that is at most 1/8 of the free memory) are computed in one parallel pass over the whole image
  when the overview is opened. For a 5 GB Deflate BigTIFF (55320 x 57844 RGB) this takes 9 s
  locally and 12 s over HTTP.
- The finer levels are computed when the pyramid view needs them, the strips decoded on all cores
  (0.2–0.5 s for a view of 1600 x 1000 pixels). The level-0 pixels of the view are kept (up to
  128 MB): zooming in further does not decode the strips again. Tested with `StripZoomCheck`.
- Large uncompressed strips (often the whole image is one strip) are divided into strips of up to
  64 rows, which are read directly. Large compressed strips can only be decoded as a whole: an
  image in one compressed strip needs the memory for all its pixels. If that is too much, a message
  says so when the file is opened, with the memory needed and how to save the image with tiles.
- Every pixel of every level was checked against the means of level 0.

**From a URL:** File > Import > Slide or Large TIFF (local or URL)... also reads a TIFF, BigTIFF, OME-TIFF or slide
from an http(s) server with range requests, reading only the tiles or strips that are needed. A
TIFF without levels is read once as a whole for its computed levels; the dialog shows the size.

Macro: `call("tiffswt.Tiff_Pyramid_Reader.open", "/data/slide.svs", "auto", "true");`
(path or URL, level, pyramid view).

## Large JPEG images

**File > Import > Large JPEG (local or URL)...** opens JPEGs of any size (up to 65535 x 65535)
with the pyramid view, from a local file or an http(s) URL. The image is never decoded as a
whole:
- **Index:** when the file is opened, the reader stores an entry point for each row of MCUs (the
  byte, the unused bits, the DC predictors).
  - Without restart markers, this needs one Huffman pass, with no IDCT (4.5 s for a
    55320 x 57844 JPEG of 200 MB).
  - With restart markers, a scan for the markers is enough (1 s).
- **Level 0:** decoded in strips, in parallel. The lower levels are computed from it as for large
  TIFFs (the overview of the example in 6 s).
- **Supported:** baseline and extended sequential Huffman JPEG, 8 bit, gray, YCbCr or RGB, all
  sampling factors, with or without restart markers.
- **Decoding:** the IDCT, the chroma upsampling and the colour conversion are those of libjpeg,
  as in ImageIO. All test JPEGs decode to the same pixels as ImageIO (all samplings, with and
  without restart markers, gray, odd sizes, also over HTTP), and so do regions of the large
  example. ImageIO itself refuses images of that size.
- **Not supported:** progressive, lossless, arithmetic-coded, 12-bit and CMYK JPEG. A local file
  of these types is opened by ImageJ instead (in memory).

Macro: `call("jpegswt.Jpeg_Pyramid_Reader.open", "/data/large.jpg", "auto", "true");`
(path or URL, level, pyramid view).

## Large FITS images (astronomy)

**File > Import > Large FITS (local or URL)...** opens FITS images of any size, from a local file
or an http(s) URL, with the pyramid view:
- Uncompressed FITS, BITPIX 8, 16, 32, 64, -32, -64 (32, 64 and -64 exact with the option
  64-bit); the first image HDU (the primary HDU or an
  IMAGE extension); of a cube the first plane. Pixel types, orientation (FITS stores the bottom
  row first) and 16-bit handling as ImageJ's FITS reader.
- No stored pyramid is needed: level k is every 2^k-th row and column (nearest neighbour), read
  directly from the file. A region at full resolution reads only its rows.
- Calibration: the pixel size in arcsec from the WCS (CD matrix or CDELT), the value unit from
  BUNIT. The display range is set from the 0.5 and 99.5 percentiles (stars would make the rest
  black); the data are not changed. The header is in Image > Show Info.
- URLs are read with HTTP range requests (several rows per request with multipart/byteranges,
  8 requests in parallel); only the rows needed are transferred.
- Measure, Analyze Particles and Process (Pyramid), Extract Region and Save As OME-Zarr work as
  for the other pyramid images.
- Not supported yet: tile-compressed FITS (fpack, `.fits.fz`; uncompress with funpack) and
  gzip-compressed `.fits.gz` (gzip cannot be read in parts).

Tested (`FitsCheck`, `RemoteFitsCheck`):
- All BITPIX types, all levels equal to ImageJ's FITS reader (every 2^k-th pixel), an IMAGE
  extension equal to astropy.
- 40000 x 40000 float32 (6.4 GB, local, in the file cache): opened in 0.4 s; a 1024 x 1024 region
  at full resolution in 0.14 s, equal to numpy; Measure (Pyramid) of 8192 x 8192 pixels at full
  resolution equal to numpy (mean, standard deviation) in 0.5 s; Analyze Particles (Pyramid) of
  the whole image at full resolution (1.6 gigapixels) in 5 s.
  Save As OME-Zarr Pyramid of the full resolution in 8.5 s (6.7 GB); the OME-Zarr equals the FITS
  (4 regions compared) – a way to make an astronomical image a Zarr pyramid.
- Remote: the PHAST Hubble mosaic of M31 at MAST (part 1, F814W, 39476 x 42214, float64,
  13.3 GB, CC BY 4.0, Chen et al. 2025): header in 1.2 s, a 512 x 512 tile at full resolution in
  1.5 s, equal to an independent read in Python. The speed depends on the server: from here MAST
  delivered about 1.5 MB/s, so the coarsest overview (every 128th row: about 100 MB) took 91 s.
  An overview needs every n-th row of the whole width, so remote reading suits fast servers or
  regions at full resolution; for repeated work, download the file.

## ASDF files (astronomy)

**File > Import > ASDF (local or URL)...** opens arrays of ASDF files (Advanced Scientific Data
Format, e.g. the data of the Roman Space Telescope), from a local file or an http(s) URL:
- If the file has several arrays, a dialog lists them by their place in the tree with size and type
  (e.g. `roman/data`, `roman/err`, `roman/dq`). Then the level and the pyramid view, as for FITS.
- Data types: 8, 16, 32 and 64-bit integers, bool8, float16, float32, float64, big and little
  endian (the 32-bit integers and the 64-bit types exact with the option 64-bit). Arrays with more
  than two axes open as a stack; views (offset, strides) and streamed arrays are supported.
- The first row is at the bottom, as for FITS.
- Blocks without compression and with lz4 are read in parts; zlib and bzp2 blocks are one stream
  and are decompressed as a whole into memory (from a URL, all compressed blocks are downloaded
  as a whole).
- If reading takes longer than half a second, a window shows the megabytes read, the speed and a
  Cancel button (also for Large FITS).
- Servers without several ranges per request (e.g. Amazon S3): neighbouring rows are read together
  in blocks of 1 MB, so the coarser levels of smaller images read as much as the full resolution
  (the level list shows how much).
- The value unit of quantities and the pixel size of Roman mosaics (`meta/wcsinfo/pixel_scale`)
  are set; the tree (YAML) is in Image > Show Info.
- Not supported: sky coordinates (gwcs), tables, complex numbers, masks, short arrays stored in the
  tree itself, and data in other files (e.g. an ASDF file that only refers to FITS files).

Macro (location, array or "auto", level or "auto", pyramid view[, "64-bit"]):

    call("asdfswt.Asdf_Pyramid_Reader.open", "/path/image.asdf", "roman/data", "auto", "true");

`call("asdfswt.Asdf_Pyramid_Reader.list", "/path/image.asdf")` returns the arrays of a file.

Tested (`AsdfCheck`): 99 arrays in files written with the Python libraries asdf 6.0 and
roman_datamodels 1.2 (simulated Roman level 1, 2 and 3 files; all data types with each
compression; views), all planes and levels equal to the values these libraries read, local and
over HTTP. 20000 x 20000 float32 (1.6 GB), level 2 opened: 0.15 s without compression, 1 s with
lz4, 2.7 s with zlib.

## 64-bit images

32-bit float holds about 7 significant digits: integers above 16,777,216 (2^24) and float64
values are rounded. With the option **64-bit (exact float64 and 32/64-bit integer values; twice
the memory)** in the dialogs of the Zarr, TIFF and FITS readers, these data types open as 64-bit
(double) images, exact (integers up to 2^53). The option is shown only for such data and is off
by default. It matters e.g. for label images with more than 16.7 million labels, or for values
with a large offset (1,000,000,000.25 is 1,000,000,000 in float).

- All levels, the pyramid view, the status bar value, Measure, Analyze Particles, Extract Region,
  Process Pyramid with Macro and Save As OME-Zarr (float64) work with 64-bit images (this needs
  an SWTImageJ with 64-bit images, `ij.process.DoubleProcessor`).
- Macros: the key `64-bit` in the options, e.g.
  `run("Zarr (SWT)...", "open=[/data/labels.ome.zarr] level=2 pyramid 64-bit");`, or the last
  argument of `call("zarrswt.Zarr_Reader.open", path, level, virtual, pyramid, "64-bit")`
  (likewise `tiffswt.Tiff_Pyramid_Reader.open` and `fitsswt.Fits_Pyramid_Reader.open`).
- Measure computes the variance and the moments of 32 and 64-bit images relative to the first
  value, so values with a large offset keep their precision (e.g. a standard deviation of 310.92
  of values around 1e9; the plain sum of squares gives 381.07).
- Tested (`Bits64Check`): float64, uint32 and int64 as OME-Zarr, tiled TIFF (tifffile: deflate
  with the floating point and the horizontal predictor) and FITS (astropy: BITPIX -64, 32 with
  BZERO 2^31, 64): all levels exact with 64-bit, equal to float without it; Measure equal to an
  exact two-pass computation, particles, Extract Region, Save As (float64) and Process (Add) exact
  or equal to ImageJ on the whole 64-bit level.

## Analysing with all ImageJ functions: full or lower resolution

A pyramid image is an ordinary ImageJ image (the level shown in the window) with the finer levels
behind it. Choose the way by the resolution you need and the size of the region:

| Goal | How | Limits |
|---|---|---|
| Overview, quick tests, whole tissue | all ImageJ commands on the image in the window | the resolution of the chosen level |
| A finer level of the whole image | open it with the Level choice of the open dialog | memory, and 2^31 pixels per plane (about 46000 x 46000) |
| A region at full resolution | selection, then Image > Extract Region from Pyramid (level 0), then any command | memory (RGB: 4 bytes per pixel) |
| Measure or count at full resolution, whole image | Analyze > Measure (Pyramid), Analyze Particles (Pyramid) | none: block by block |
| Filters or conversions at full resolution | Process > Process Pyramid with Macro: any macro, the result is a new pyramid | the macro must keep the image size |
| Any other analysis at full resolution | a macro that extracts tiles (below) | objects on tile borders (see below) |

**Lower resolution.** Every command, macro and plugin works on the image in the window. Pick the
level when opening: the finest level that fits in memory gives the most detail. The calibration is
that of the level, so areas and lengths are in real units and comparable between levels (e.g.
µm, from the slide or OME metadata). Without "Pyramid view" the level opens as a plain image.
Coarse levels are good for tissue detection, overview measurements and finding regions of
interest; small objects (nuclei) need level 0 or 1.

**A region at full resolution.** Draw a selection on the overview, run Image > Extract Region from Pyramid... with level 0 and use any ImageJ command on
the new image. Its origin is that of the region, so measured positions (X, Y) are positions in
the whole image.

**The whole image at full resolution.** The pyramid commands read the level block by block, so
the size of the image does not matter:
- Measure (Pyramid) and Analyze Particles (Pyramid) give the same values as ImageJ on the whole
  level; particles on block borders are counted once and whole. RGB slides are converted to
  8-bit per block (gray, a color channel, hue, saturation or brightness).
- Process Pyramid with Macro runs any macro on the blocks (filters, background subtraction,
  color conversion, GPU commands) and writes a new pyramid, which can then be measured or
  analysed the same way, e.g. convert to 8-bit, then Analyze Particles (Pyramid).

**Your own analysis in tiles.** For anything else, a macro can extract the image tile by tile
and run any commands on each tile. Example (tested with CMU-1.svs, 46000 x 32914 pixels: 108
tiles of 4096 x 4096 in 18 s):
```
// the pyramid image (here the overview, 16 times smaller than level 0) is the current image
setBatchMode(true);
id = getImageID();
f = 16;              // overview pixels -> level 0 pixels
tile = 4096 / f;     // tiles of 4096 x 4096 pixels of level 0
count = 0;
for (y = 0; y < getHeight(); y += tile) {
  for (x = 0; x < getWidth(); x += tile) {
    selectImage(id);
    makeRectangle(x, y, tile, tile);
    run("Extract Region from Pyramid...", "level=0");
    // any ImageJ commands on the full-resolution tile:
    run("8-bit");
    setThreshold(0, 120);
    run("Analyze Particles...", "size=20-2000 display clear");
    count += nResults;
    close();
  }
}
print(count + " particles");
```
- The factor `f` is the width of level 0 divided by the width of the image (see the level list
  of the open dialog).
- Objects on tile borders are cut in two and counted twice. For counts and particle
  measurements use Analyze Particles (Pyramid), which handles the borders; or extract the tiles
  with an overlap and keep only the objects whose centroid lies in the tile.
- Filters near tile borders lack the neighboring pixels: extract an overlap of at least the
  filter radius, or use Process Pyramid with Macro, which does this.
- Within a selection: loop over the tiles of its bounds and skip tiles outside it.

**Macros.** The pyramid commands accept the level as a number (`level=0`) as well as the label of
the dialog (`level=[0: 46000 x 32914]`), whose sizes depend on the region.

## Analysis of pyramid images

The image in the window is the overview level; all ImageJ commands work on it. Two commands
analyse the finer levels, up to the full resolution.

**Image > Extract Region from Pyramid...** reads the region of the selection (or the whole
image) from a finer level as a normal image.
- The calibration is that of the level.
- The origin is that of the region, so measured positions are those in the whole image.
- A non-rectangular selection is transferred.
- Composite images give all channels.

**Analyze > Analyze Particles (Pyramid)...** runs the particle analysis on a finer level, block
by block:
- It uses the threshold set on the image (Image > Adjust > Threshold).
- The blocks overlap, and each particle is counted once, in the block that holds its centroid.
- Particles larger than the overlap are not counted; the Log reports how many.
- The blocks are analysed in parallel by ImageJ's particle analyzer, with the measurements of
  Analyze > Set Measurements.
- The result is one table with positions in the whole image, a summary, and the outlines as an
  overlay on the overview.
- A selection limits the analysis.
- It works for levels of any size, e.g. a 65536 × 65536 level (4.3 gigapixels) in 3.4 s.
- It gives the same particles and areas as Analyze Particles on the whole level in memory
  (tested with `ParticleCheck`).
- RGB images (slides): the dialog converts each block to 8-bit – Gray (as Image > Type > 8-bit),
  Red, Green, Blue, Hue, Saturation or Brightness – and thresholds it with a fixed range: set by
  hand (Lower/Upper) or computed once with an automatic method (Otsu, Default, ...) from the
  converted overview (in the selection), for objects darker or brighter than the background. The
  preview shows the thresholded pixels of the overview in red. Intensity measurements are of the
  converted values. Compared with ImageJ's analysis of the whole converted level (`RgbParticleCheck`,
  CMU-1.svs level 1): counts, areas, centroids and means equal.
  Macro: `run("Analyze Particles (Pyramid)...", "convert=Gray method=Otsu objects=[Darker than background] lower=0 upper=150 level=[1: 11500 x 8228] size=20-2000 circularity=0.00-1.00 block=2048 overlap=256 show summarize");`

**Analyze > Measure (Pyramid)...** measures the selection, all ROI Manager selections or
the whole image at a finer level, block by block.
- The selections drawn on the overview are scaled to the level.
- It uses the measurements of Analyze > Set Measurements and adds rows to the Results table.
- The values equal ImageJ's Measure on the whole level for rectangles, ovals, polygons and
  composite selections; all 30 columns were tested with `PyramidOpsCheck`.
- Mode and median are exact for 8-bit, 16-bit and RGB; for 32-bit they are exact to 1/65536 of
  the range.
- Line selections (straight, segmented, freehand) give the length, the angle and the statistics of
  the pixels of the level along the line, or under a line wider than 1. Only the tiles under the
  line are read. The values equal ImageJ's Measure on the whole level for lines of width 1; a wide
  line covers exactly its length x width, which differs slightly from ImageJ's area at the ends and
  edges (tested with `LineMeasureCheck`). Point and angle selections are not measured.
- `Length` is in the unit of the image (e.g. µm), so it is the same at all levels; `Length (px)` is
  the length in pixels of the measured level.
- The blocks are measured in parallel on all cores: 32768 x 32768 pixels (8-bit, zstd) in 0.6 s
  (4.5 s before, 10 cores), a slide of 46000 x 32914 pixels (RGB, JPEG) in 5.5 s (17 s before).
  Esc cancels.

**Process > Process Pyramid with Macro...** runs a macro on a level, block by block, and
writes the result as a new OME-Zarr pyramid (Zarr v3, zstd), which is opened with the pyramid
view. The source is not changed.
- Each block is the current image of the macro (batch mode). It has an overlap on all sides,
  the calibration of the level and the display range of the image.
- Set the overlap at least to the filter radius. A Gaussian blur in blocks then equals the blur
  of the whole level exactly (tested).
- The macro may change the type (e.g. to 32-bit) but not the size.
- Automatic operations (auto contrast, auto threshold) differ from block to block: use fixed
  values, e.g. `setMinAndMax(0, 4000); run("8-bit");`.
- The coarser levels are 2 × 2 means.
- GPU plugin commands work in the macro too, e.g. `run("GPU Gaussian Blur...", "sigma=8");`.
  GPU Gaussian Blur, Median, Invert and Subtract Background in blocks gave exactly the same
  result as on the whole level (tested). FFT filters such as GPU Bandpass Filter do not
  (a Fourier transform needs the whole image).
- Speed: a 65536 × 65536 level (Gaussian blur and Invert, 256 blocks) takes 38 s.

Macros:
```
run("Measure (Pyramid)...", "level=[0: 65536 x 65536]");
run("Process Pyramid with Macro...", "level=[0: 65536 x 65536] text1=[run(\"Gaussian Blur...\", \"sigma=8\");] overlap=64 block=4096 output=/data/result.ome.zarr open");
run("Extract Region from Pyramid...", "level=[0: 640 x 480 (0 MB)] all");
run("Analyze Particles (Pyramid)...", "level=[0: 65536 x 65536] size=5-20000 circularity=0.00-1.00 block=4096 overlap=256 show display summarize");
```

## Full resolution for 3D analyses (VolumeProvider)

With an SWTImageJ that has `ij.gui.VolumeProvider`, the pyramid view also gives 3D tools the
full resolution behind the displayed stack: the levels, their sizes and downsample factors in
x, y and z, the chunk size and `readBlock(level, c, t, x, y, z, w, h, d)`. A 3D viewer can show a
coarse level for speed and measure at level 0 in blocks. `VolumeProvider.of(imp)` returns the
provider of an image, or null. With an older SWTImageJ the plugin works as before, without the
interface (the class `PyramidVolumeView` is only loaded if the interface exists).

## Menu commands

- File > Import > Zarr (SWT)... – a `.zarr` folder.
- File > Import > Zarr Zip (SWT)... – a zipped Zarr store.
- File > Import > Zarr URL (SWT)... – an http(s) address.
- File > Import > Large FITS (local or URL)... – FITS images of any size (astronomy), also over HTTP.
- File > Import > ASDF (local or URL)... – arrays of ASDF files (astronomy, e.g. Roman Space Telescope), also over HTTP.
- File > Import > Slide or Large TIFF (local or URL)... – whole-slide images (Aperio SVS, Hamamatsu NDPI), tiled or pyramidal TIFF (OME-TIFF, BigTIFF) and large TIFFs without levels (computed levels), from a file or an http(s) URL (range requests).
- File > Import > Large JPEG (local or URL)... – JPEGs of any size, decoded in strips, with computed levels.
- Image > Extract Region from Pyramid... – a region of a finer level as an image.
- Analyze > Analyze Particles (Pyramid)... – the particle analysis of a finer level, block by block.
- Analyze > Measure (Pyramid)... – measurements of selections at a finer level.
- Process > Process Pyramid with Macro... – a macro on a finer level, block by block, written as a new OME-Zarr pyramid.
- File > Save As > OME-Zarr Pyramid... – saves an image, or converts a pyramid from its full resolution.

## Macros

```
call("zarrswt.Zarr_Reader.open", "/data/image.ome.zarr", "0", "true");  // location, level, virtual
```

With the command: `run("Zarr (SWT)...", "open=/data/image.ome.zarr level=1 virtual");`

## Previews for file browsers

`zarrswt.Preview` lets a file browser (e.g. a thumbnail view) use the plugin. A browser can call it by reflection, so it needs no dependency on the plugin:

- `accepts(path)`: true for a Zarr folder, a `.zarr.zip` file, a slide or tiled TIFF, a FITS or an ASDF file, and a JPEG with more than 64 megapixels.
- `thumbnail(path, size)`: a small `ImagePlus` from the coarsest level that is at least `size` pixels wide or high. It uses the middle z plane, and the channels of an OME-Zarr image as a composite with their colors. A large JPEG is not decoded fully: the preview uses the mean of each 8 × 8 block (a few seconds for gigapixels).
- `open(path)`: opens the file with its reader and the dialog of the levels.

## Build

Requires Java 21 and Maven. Copy `org.eclipse.swt.imagej_*.jar` from your SWTImageJ
installation (folder `plugins`) to `lib/org.eclipse.swt.imagej.jar`, or pass its location
with `-Dswtimagej.jar=...`. The jar must contain the pyramid API (`ij.gui.ViewportProvider`
and `ij.gui.VolumeProvider`): until it is released, build it from the SWTImageJ branch `develop`. The build only reads
this jar; it does not change SWTImageJ. Then:

```
mvn package
```

Results:
- `target/Zarr_Reader_SWT.jar` – the plugin with zarr-java and its libraries (about 30 MB). Their
  packages are renamed (`zarrswt.lib.*`), so other jars in `plugins/jars` (e.g. Bio-Formats, which
  contains older Jackson, Guava and Apache Commons classes) don't interfere.

The AWS S3 SDK and the zarr-java command line tool are left out.

## Install

From a release: unzip `swtimagej-zarr-<version>.zip` into the SWTImageJ folder (it contains
`plugins/Zarr_Reader_SWT.jar`) and restart SWTImageJ. The
plugin needs an SWTImageJ with the pyramid API (branch `develop`, until it is released).

From a build:

1. Copy `Zarr_Reader_SWT.jar` into the `plugins` folder of SWTImageJ.
2. Restart SWTImageJ.

The jars which earlier versions installed in `plugins/jars` (zarr-java, Jackson, ...) are not used
any more and can be removed, unless another plugin needs them.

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

Eclipse Public License 2.0 (see LICENSE), also the TIFF, FITS, ASDF and JPEG readers. zarr-java and the
libraries in the jar have their own permissive licenses (MIT, Apache-2.0, BSD); see
THIRD-PARTY-NOTICES.md and the folder `licenses`. No library is under the GPL or LGPL (OkHttp
contains the Public Suffix List data, MPL-2.0).

## Release

A tag `v<version>` (the version of pom.xml) builds the plugin against SWTImageJ (branch
`develop`) with GitHub Actions and publishes a GitHub Release with the zip:
`git tag v0.1.0 && git push origin v0.1.0`
