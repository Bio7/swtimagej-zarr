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
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.gui.GenericDialog;
import ij.measure.Calibration;
import ij.plugin.PlugIn;
import ij.process.ImageProcessor;
import ij.process.LUT;
import tiffswt.TiffPyramid;

/**
 * Process > Process Pyramid with Macro: runs a macro on a level of a pyramid image (e.g.
 * the full resolution), block by block, and writes the result as a new OME-Zarr pyramid
 * (Zarr v3, zstd), which is opened with the pyramid view. The source is not changed.
 * <p>
 * Each block is read with an overlap on all sides (at least the radius of the filters
 * of the macro), the macro runs on it in batch mode (the block is the current image,
 * with the calibration of the level and the display range of the image: conversions to
 * 8-bit are the same for all blocks), and the core of its result is written. The macro
 * must not change the size of the image (it may change the type, e.g. to 8-bit or
 * 32-bit). Operations that need statistics of the whole image (auto contrast, auto
 * threshold) give different results per block: use fixed values instead. The coarser
 * levels of the result are the 2 x 2 means of the level below.
 * <p>
 * Macro: {@code run("Process Pyramid with Macro...", "level=0 text1=[run(\"Gaussian Blur...\", \"sigma=4\");] overlap=32 block=2048 output=/path/result.ome.zarr all open");}
 */
public class Pyramid_Process implements PlugIn {

	private static final int CHUNK = 512;
	private static String code = "run(\"Gaussian Blur...\", \"sigma=4\");";
	private static int overlap = 32, blockSize = 2048;
	private static boolean allChannels = true, openResult = true;

	@Override
	public void run(String arg) {

		ImagePlus imp = IJ.getImage();
		PyramidView view = PyramidTools.viewOf(imp, true);
		if(view == null)
			return;
		TiledPyramid p = view.getPyramid();
		int overview = view.getOverviewLevel();
		List<String> labels = new ArrayList<>();
		for(int l = 0; l <= overview; l++)
			labels.add(String.format(Locale.ROOT, "%d: %d x %d", l, p.getWidth(l), p.getHeight(l)));
		int nc = PyramidTools.channels(imp);
		PyramidTools.levelOption(labels);
		GenericDialog gd = new GenericDialog("Process Pyramid with Macro");
		gd.addChoice("Level:", labels.toArray(new String[0]), labels.get(0));
		gd.addTextAreas(code, null, 8, 60);
		gd.addNumericField("Overlap:", overlap, 0, 6, "pixels (>= filter radius)");
		gd.addNumericField("Block size:", blockSize, 0, 6, "pixels (multiple of " + CHUNK + ")");
		gd.addStringField("Output:", defaultOutput(imp, p), 50);
		if(nc > 1)
			gd.addCheckbox("All channels", allChannels);
		gd.addCheckbox("Open the result", openResult);
		gd.addMessage("The macro runs on each block (the current image, batch mode); the result is\n"
				+ "written as a new OME-Zarr pyramid. It must not change the image size. Use fixed\n"
				+ "values instead of automatic ones (e.g. setMinAndMax(0, 4000) before 8-bit).");
		gd.showDialog();
		if(gd.wasCanceled())
			return;
		int level = gd.getNextChoiceIndex();
		code = gd.getNextText();
		overlap = Math.max(0, (int)gd.getNextNumber());
		blockSize = Math.max(CHUNK, ((int)gd.getNextNumber() + CHUNK - 1) / CHUNK * CHUNK);
		String output = gd.getNextString().trim();
		boolean all = nc > 1 && gd.getNextBoolean();
		if(nc > 1)
			allChannels = all;
		openResult = gd.getNextBoolean();
		try {
			String path = process(imp, level, code, overlap, blockSize, output, all);
			if(path != null && openResult)
				Zarr_Reader.open(path, "auto", "false", "true");
		} catch(Throwable e) {
			IJ.handleException(e);
		}
	}

	/* Next to the source: <name>_processed.ome.zarr (a new name if it exists) */
	private static String defaultOutput(ImagePlus imp, TiledPyramid p) {

		Path dir = null;
		if(p instanceof ZarrImage z && !z.getLocation().startsWith("http"))
			dir = Paths.get(z.getLocation()).toAbsolutePath().getParent();
		else if(p instanceof TiffPyramid t && t.getPath() != null)
			dir = t.getPath().toAbsolutePath().getParent();
		if(dir == null)
			dir = Paths.get(IJ.getDirectory("home"));
		String name = PyramidTools.shortTitle(imp).replaceAll("(\\.ome)?\\.(zarr|tiff?|svs)$", "");
		Path out = dir.resolve(name + "_processed.ome.zarr");
		for(int i = 2; Files.exists(out); i++)
			out = dir.resolve(name + "_processed" + i + ".ome.zarr");
		return out.toString();
	}

	/** One block of the work: channel, core (x, y, w, h) and the region read (with the overlap). */
	private static final class Block {

		final int c, x, y, w, h, rx, ry, rw, rh;

		Block(int c, int x, int y, int w, int h, int rx, int ry, int rw, int rh) {

			this.c = c;
			this.x = x;
			this.y = y;
			this.w = w;
			this.h = h;
			this.rx = rx;
			this.ry = ry;
			this.rw = rw;
			this.rh = rh;
		}
	}

	/**
	 * Processes a level with a macro, block by block, and writes the result as an OME-Zarr
	 * pyramid. Returns the path of the result (null if canceled).
	 */
	public static String process(ImagePlus imp, int level, String macro, int overlap, int blockSize, String output, boolean allChannels) throws Exception {

		long t0 = System.currentTimeMillis();
		PyramidView view = PyramidTools.viewOf(imp, false);
		TiledPyramid p = view.getPyramid();
		Path out = Paths.get(output);
		if(Files.exists(out))
			throw new IllegalArgumentException("The output exists: " + out + "\nChoose another name.");
		int lw = p.getWidth(level), lh = p.getHeight(level);
		int[] plane = PyramidTools.plane(imp, view, level);
		int nc = PyramidTools.channels(imp);
		List<Integer> channels = new ArrayList<>();
		if(allChannels && nc > 1)
			for(int c = 0; c < nc; c++)
				channels.add(c);
		else
			channels.add(nc > 1 ? plane[1] : 0);
		List<Block> blocks = new ArrayList<>();
		for(int ci = 0; ci < channels.size(); ci++)
			for(int y = 0; y < lh; y += blockSize)
				for(int x = 0; x < lw; x += blockSize) {
					int w = Math.min(blockSize, lw - x), h = Math.min(blockSize, lh - y);
					int rx = Math.max(0, x - overlap), ry = Math.max(0, y - overlap);
					int rw = Math.min(lw, x + w + overlap) - rx, rh = Math.min(lh, y + h + overlap) - ry;
					blocks.add(new Block(ci, x, y, w, h, rx, ry, rw, rh));
				}
		int threads = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
		ExecutorService readers = Executors.newFixedThreadPool(threads);
		ExecutorService writers = Executors.newFixedThreadPool(threads);
		List<Future<?>> writes = new ArrayList<>();
		OmeZarrWriter[] writer = new OmeZarrWriter[1];
		int[] outBits = new int[1];
		int nLevels = OmeZarrWriter.autoLevels(lw, lh, CHUNK);
		try {
			/* Read ahead (a window of blocks), the macro runs in this thread (the macro interpreter is not thread-safe) */
			int ahead = threads * 2;
			List<Future<ImageProcessor>> reads = new ArrayList<>();
			for(int i = 0; i < blocks.size(); i++)
				reads.add(null);
			for(int i = 0; i < Math.min(ahead, blocks.size()); i++)
				reads.set(i, submitRead(readers, p, level, plane, channels, blocks.get(i)));
			for(int i = 0; i < blocks.size(); i++) {
				if(i + ahead < blocks.size())
					reads.set(i + ahead, submitRead(readers, p, level, plane, channels, blocks.get(i + ahead)));
				Block b = blocks.get(i);
				ImageProcessor bip = reads.get(i).get();
				reads.set(i, null);
				ImageProcessor result = runMacro(imp, view, level, macro, bip, b, channels.get(b.c));
				if(writer[0] == null) {
					outBits[0] = result.getBitDepth();
					writer[0] = new OmeZarrWriter(out, lw, lh, channels.size(), 1, 1, outBits[0], false, CHUNK, nLevels,
							PyramidTools.levelCalibration(imp, view, level, 0, 0));
				} else if(result.getBitDepth() != outBits[0])
					throw new IllegalStateException("The macro gives different image types for different blocks");
				/* The core of the block */
				result.setRoi(b.x - b.rx, b.y - b.ry, b.w, b.h);
				ImageProcessor core = result.crop();
				Block fb = b;
				writes.add(writers.submit(() -> {
					writer[0].writeBlock(0, fb.c, 0, fb.x, fb.y, core);
					return null;
				}));
				IJ.showProgress(i + 1, blocks.size() + 1);
				IJ.showStatus("Block " + (i + 1) + "/" + blocks.size());
				if(IJ.escapePressed()) {
					IJ.showStatus("Canceled");
					return null;
				}
			}
			for(Future<?> f : writes)
				f.get();
			/* The coarser levels, the channels (display ranges from the coarsest level) */
			IJ.showStatus("Levels of the result");
			writer[0].buildLevels(writers, null);
			setChannels(writer[0], imp, channels, outBits[0]);
		} finally {
			readers.shutdownNow();
			writers.shutdownNow();
			ij.macro.Interpreter.batchMode = false;
			IJ.showProgress(1.0);
		}
		double seconds = (System.currentTimeMillis() - t0) / 1000.0;
		IJ.showStatus("Processed " + blocks.size() + " blocks in " + IJ.d2s(seconds, 1) + " s: " + out.getFileName());
		IJ.log("Process Pyramid with Macro: " + blocks.size() + " blocks of level " + level + " (" + lw + " x " + lh + ") in " + IJ.d2s(seconds, 1) + " s -> " + out);
		return out.toString();
	}

	private static Future<ImageProcessor> submitRead(ExecutorService pool, TiledPyramid p, int level, int[] plane, List<Integer> channels, Block b) {

		return pool.submit(() -> PyramidView.readRegion(p, level, plane[0], channels.get(b.c), plane[2], b.rx, b.ry, b.rw, b.rh, false));
	}

	/* Runs the macro on a block (with the calibration of the level and the display of the channel) */
	private static ImageProcessor runMacro(ImagePlus imp, PyramidView view, int level, String macro, ImageProcessor bip, Block b, int channel) {

		ImageProcessor display = imp instanceof CompositeImage ci ? ci.getChannelLut(channel + 1) == null ? imp.getProcessor() : null : imp.getProcessor();
		if(imp instanceof CompositeImage ci) {
			LUT lut = ci.getChannelLut(channel + 1);
			bip.setLut(lut);
			bip.setMinAndMax(lut.min, lut.max);
		} else if(display != null && bip.getBitDepth() != 24) {
			bip.setColorModel(display.getColorModel());
			bip.setMinAndMax(display.getMin(), display.getMax());
		}
		ImagePlus block = new ImagePlus("block", bip);
		Calibration cal = PyramidTools.levelCalibration(imp, view, level, b.rx, b.ry);
		block.setCalibration(cal);
		/*
		 * The block is the current image of the macro, also if this command is called from a
		 * macro or with IJ.run(imp, ...), which set a temporary current image for the thread
		 */
		ImagePlus previous = ij.WindowManager.getTempCurrentImage();
		ij.WindowManager.setTempCurrentImage(block);
		ImagePlus r;
		try {
			r = new ij.macro.Interpreter().runBatchMacro(macro, block);
		} finally {
			ij.WindowManager.setTempCurrentImage(previous);
		}
		/*
		 * The block (changed by the macro), or a new image of its size the macro made (e.g. with
		 * Duplicate); not the current image of a macro that runs this command
		 */
		ImagePlus result = r != null && r != block && r != imp && r.getWidth() == b.rw && r.getHeight() == b.rh && r.getID() != imp.getID() ? r : block;
		if(result.getWidth() != b.rw || result.getHeight() != b.rh)
			throw new IllegalStateException("The macro changed the size of the image (" + b.rw + " x " + b.rh + " -> " + result.getWidth() + " x " + result.getHeight()
					+ "): it must keep the size");
		return result.getProcessor();
	}

	/* The OME channel metadata: labels and colors of the source, display ranges from the coarsest level */
	private static void setChannels(OmeZarrWriter writer, ImagePlus imp, List<Integer> channels, int bits) throws Exception {

		List<java.util.Map<String, Object>> list = new ArrayList<>();
		for(int c = 0; c < writer.outChannels(); c++) {
			double[] range = writer.coarseRange(c);
			String color, label;
			if(bits == 24) {
				color = new String[]{"FF0000", "00FF00", "0000FF"}[c % 3];
				label = new String[]{"Red", "Green", "Blue"}[c % 3];
			} else {
				int src = channels.get(c);
				Color col = Color.white;
				if(imp instanceof CompositeImage ci && ci.getChannelLut(src + 1) != null) {
					LUT lut = ci.getChannelLut(src + 1);
					col = new Color(lut.getRed(255), lut.getGreen(255), lut.getBlue(255));
				}
				color = String.format("%02X%02X%02X", col.getRed(), col.getGreen(), col.getBlue());
				label = imp.getNChannels() > 1 ? "Channel " + (src + 1) : "Processed";
			}
			list.add(OmeZarrWriter.channel(label, color, range[0], range[1]));
		}
		writer.writeChannels(list, null);
	}
}
