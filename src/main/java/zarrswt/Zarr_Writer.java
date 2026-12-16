/*******************************************************************************
 * Copyright (c) 2026 M. Austenfeld
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     M. Austenfeld
 *******************************************************************************/
package zarrswt;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.gui.GenericDialog;
import ij.io.SaveDialog;
import ij.measure.Calibration;
import ij.plugin.PlugIn;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * File > Save As > OME-Zarr Pyramid...: saves an image as an OME-Zarr 0.5 pyramid (Zarr v3,
 * zstd): all channels, slices and frames, the calibration and the channel colors and display
 * ranges. The levels below the full resolution are 2 x 2 means. Images, stacks and virtual
 * stacks are written plane by plane in blocks; a pyramid image (Zarr or tiled TIFF opened with
 * the pyramid view) can be written from its full resolution, block by block (a conversion
 * without loading the image).
 * <p>
 * Macro: {@code run("OME-Zarr Pyramid...", "save=/data/image.ome.zarr source=[Full resolution (pyramid level 0)] chunk=512 open (or the beginning of a choice: source=[Full resolution])");}
 * or {@code call("zarrswt.Zarr_Writer.save", path, "full"|"image", "512", "false");}
 */
public class Zarr_Writer implements PlugIn {

	private static final String[] SOURCES = {"Full resolution (pyramid level 0)", "This image (the overview in memory)"};
	private static final String[] CHUNKS = {"256", "512", "1024"};
	private static String chunkChoice = "512";
	private static boolean openResult;

	@Override
	public void run(String arg) {

		ImagePlus imp = IJ.getImage();
		PyramidView view = PyramidTools.viewOf(imp, false);
		String name = PyramidTools.shortTitle(imp).replaceAll("(\\.ome)?\\.(zarr|tiff?|svs|ndpi|tif|png|jpe?g)$", "");
		SaveDialog sd = new SaveDialog("Save as OME-Zarr Pyramid", name + ".ome", ".zarr");
		if(sd.getFileName() == null)
			return;
		String path = sd.getDirectory() + sd.getFileName();
		if(!path.endsWith(".zarr"))
			path += ".zarr";
		PyramidTools.choiceOption("source", SOURCES);
		GenericDialog gd = new GenericDialog("OME-Zarr Pyramid");
		if(view != null)
			gd.addChoice("Source:", SOURCES, SOURCES[0]);
		gd.addChoice("Chunk size:", CHUNKS, chunkChoice);
		gd.addCheckbox("Open the result (pyramid view)", openResult);
		gd.addMessage(describe(imp, view));
		gd.showDialog();
		if(gd.wasCanceled())
			return;
		boolean full = view != null && gd.getNextChoiceIndex() == 0;
		chunkChoice = gd.getNextChoice();
		openResult = gd.getNextBoolean();
		try {
			save(imp, path, full ? "full" : "image", chunkChoice, String.valueOf(openResult));
		} catch(Throwable e) {
			IJ.handleException(e);
		}
	}

	private static String describe(ImagePlus imp, PyramidView view) {

		String s = "Image: " + imp.getWidth() + " x " + imp.getHeight() + ", " + imp.getNChannels() + " channel(s), " + imp.getNSlices() + " slice(s), " + imp.getNFrames()
				+ " frame(s), " + (imp.getBitDepth() == 24 ? "RGB" : imp.getBitDepth() + "-bit");
		if(view != null) {
			TiledPyramid p = view.getPyramid();
			s += "\nFull resolution: " + p.getWidth(0) + " x " + p.getHeight(0) + " (" + p.getLevelCount() + " levels)";
		}
		return s + "\nZarr v3, zstd; the coarser levels are 2 x 2 means.";
	}

	/**
	 * Saves the image as an OME-Zarr pyramid. source: "full" (the full resolution of a pyramid
	 * image) or "image" (the image itself). Returns the path (also for call() in macros).
	 */
	public static String save(ImagePlus imp, String path, String source, String chunkSize, String open) throws Exception {

		long t0 = System.currentTimeMillis();
		Path out = Paths.get(path);
		if(Files.exists(out))
			throw new IllegalArgumentException("The output exists: " + out + "\nChoose another name.");
		int chunk = Integer.parseInt(chunkSize.trim());
		PyramidView view = PyramidTools.viewOf(imp, false);
		boolean full = view != null && source != null && source.startsWith("full");
		TiledPyramid p = full ? view.getPyramid() : null;
		int w = full ? p.getWidth(0) : imp.getWidth(), h = full ? p.getHeight(0) : imp.getHeight();
		int nc = imp.getNChannels(), nz = imp.getNSlices(), nt = imp.getNFrames();
		/* The full resolution of a pyramid reduced in z: all planes of level 0 */
		if(full && p.getDepth(0) > 1)
			nz = p.getDepth(0);
		int bits = full ? p.getBitDepth() : imp.getBitDepth();
		Calibration cal = full ? PyramidTools.levelCalibration(imp, view, 0, 0, 0) : imp.getCalibration();
		boolean signed16 = imp.getCalibration().isSigned16Bit();
		int levels = OmeZarrWriter.autoLevels(w, h, chunk);
		OmeZarrWriter writer = new OmeZarrWriter(out, w, h, nc, nz, nt, bits, signed16, chunk, levels, cal);
		int threads = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			/* Level 0: blocks aligned to the chunks (written in parallel without sharing chunks) */
			int block = full ? Math.max(chunk, 2048 / chunk * chunk) : chunk;
			List<int[]> tasks = new ArrayList<>(); // t, c, z, x, y
			for(int t = 0; t < nt; t++)
				for(int c = 0; c < nc; c++)
					for(int z = 0; z < nz; z++)
						for(int y = 0; y < h; y += block)
							for(int x = 0; x < w; x += (full ? block : w))
								tasks.add(new int[]{t, c, z, x, y});
			int total = tasks.size() + levels;
			AtomicInteger done = new AtomicInteger();
			List<Future<?>> futures = new ArrayList<>();
			ImageStack stack = imp.getStack();
			/* Image source: one plane in memory at a time (virtual stacks read it), its bands in parallel */
			int lastIndex = -1;
			ImageProcessor plane = null;
			for(int[] k : tasks) {
				if(IJ.escapePressed())
					throw new RuntimeException(ij.Macro.MACRO_CANCELED);
				int t = k[0], c = k[1], z = k[2], x = k[3], y = k[4];
				int bw = full ? Math.min(block, w - x) : w, bh = Math.min(block, h - y);
				if(full) {
					futures.add(pool.submit(() -> {
						ImageProcessor ip = PyramidView.readRegion(p, 0, t, c, z, x, y, bw, bh, false);
						writer.writeBlock(t, c, z, x, y, ip);
						progress(done, total);
						return null;
					}));
					/* A window of blocks in memory */
					if(futures.size() >= threads * 3)
						waitFor(futures, threads);
				} else {
					int index = imp.getStackIndex(c + 1, z + 1, t + 1);
					if(index != lastIndex) {
						for(Future<?> f : futures)
							f.get();
						futures.clear();
						plane = stack.getProcessor(index);
						lastIndex = index;
					}
					ImageProcessor src = plane;
					futures.add(pool.submit(() -> {
						ImageProcessor band;
						synchronized(src) {
							src.setRoi(0, y, w, bh);
							band = src.crop();
						}
						writer.writeBlock(t, c, z, 0, y, band);
						progress(done, total);
						return null;
					}));
				}
			}
			for(Future<?> f : futures)
				f.get();
			IJ.showStatus("OME-Zarr: levels");
			writer.buildLevels(pool, () -> progress(done, total));
			/* Channels: colors and display ranges of the image */
			List<Map<String, Object>> channels = new ArrayList<>();
			for(int c = 0; c < nc; c++) {
				if(bits == 24) {
					String[] names = {"Red", "Green", "Blue"}, colors = {"FF0000", "00FF00", "0000FF"};
					for(int k = 0; k < 3; k++)
						channels.add(OmeZarrWriter.channel(nc > 1 ? names[k] + " " + (c + 1) : names[k], colors[k], 0, 255));
					continue;
				}
				LUT lut = imp instanceof CompositeImage ci ? ci.getChannelLut(c + 1) : null;
				ImageProcessor ip = imp.getProcessor();
				double min = lut != null ? lut.min : ip.getMin(), max = lut != null ? lut.max : ip.getMax();
				Color col = lut != null ? new Color(lut.getRed(255), lut.getGreen(255), lut.getBlue(255)) : lutColor(ip);
				if(signed16) {
					min -= 32768;
					max -= 32768;
				}
				String label = stack.getSliceLabel(imp.getStackIndex(c + 1, 1, 1));
				if(label == null || label.isBlank() || label.length() > 60)
					label = nc > 1 ? "Channel " + (c + 1) : PyramidTools.shortTitle(imp);
				channels.add(OmeZarrWriter.channel(label, String.format("%02X%02X%02X", col.getRed(), col.getGreen(), col.getBlue()), min, max));
			}
			writer.writeChannels(channels, PyramidTools.shortTitle(imp));
		} catch(RuntimeException e) {
			if(ij.Macro.MACRO_CANCELED.equals(e.getMessage())) {
				IJ.showStatus("Canceled: the incomplete " + out.getFileName() + " was kept");
				return null;
			}
			throw e;
		} finally {
			pool.shutdownNow();
			IJ.showProgress(1.0);
		}
		double s = (System.currentTimeMillis() - t0) / 1000.0;
		IJ.log("Saved as OME-Zarr pyramid: " + out + " (" + w + " x " + h + ", " + nc + " c, " + nz + " z, " + nt + " t, " + levels + " levels, "
				+ (full ? "from the full resolution" : "from the image") + ") in " + IJ.d2s(s, 1) + " s");
		IJ.showStatus("Saved " + out.getFileName() + " in " + IJ.d2s(s, 1) + " s");
		if(Boolean.parseBoolean(open))
			Zarr_Reader.open(out.toString(), "auto", "false", "true");
		return out.toString();
	}

	/* The color of the brightest LUT entry (e.g. white for grays, green for a green LUT) */
	private static Color lutColor(ImageProcessor ip) {

		java.awt.image.IndexColorModel cm = ip.isColorLut() || ip.getColorModel() instanceof java.awt.image.IndexColorModel ? (java.awt.image.IndexColorModel)ip.getColorModel()
				: null;
		if(cm == null || ip.isInvertedLut())
			return Color.white;
		return new Color(cm.getRed(255), cm.getGreen(255), cm.getBlue(255));
	}

	private static void progress(AtomicInteger done, int total) {

		IJ.showProgress(done.incrementAndGet(), total);
	}

	/* Waits until at most 'keep' tasks are running */
	private static void waitFor(List<Future<?>> futures, int keep) throws Exception {

		while(futures.size() > keep)
			futures.remove(0).get();
	}
}
