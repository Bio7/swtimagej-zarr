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
package tiffswt;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

/**
 * Hamamatsu NDPI: a level is a single JPEG (the full resolution often larger than a JPEG decoder
 * can handle) with restart markers; the tag McuStarts (65426) gives the offset of every restart
 * interval. With a restart interval that divides the MCU rows, each interval is a rectangle of
 * the image (segment). Neighboring segments are joined to virtual tiles: a JPEG of their size
 * with the header of the strip (the size in the SOF changed) and the scan data of the segments
 * (the restart markers numbered again), decoded as an independent image (as OpenSlide does).
 */
final class Ndpi {

	/* The virtual tiles: about this many pixels */
	private static final int TILE_PIXELS = 1 << 19;

	private final byte[] header; // SOI ... SOS (the start of the scan data)
	private final int sof; // the offset of the height (and width) in the SOF segment
	private final int segW, segH, across, down; // a segment (restart interval) and their number
	private final int m, n; // segments across and down per virtual tile
	private final long[] starts; // of the segments, from the start of the strip
	private final long stripLength;

	private Ndpi(byte[] header, int sof, int segW, int segH, int across, int down, long[] starts, long stripLength) {

		this.header = header;
		this.sof = sof;
		this.segW = segW;
		this.segH = segH;
		this.across = across;
		this.down = down;
		this.starts = starts;
		this.stripLength = stripLength;
		m = Math.max(1, 1024 / segW);
		n = Math.max(1, TILE_PIXELS / (m * segW * segH));
	}

	/** Prepares the virtual tiles of a NDPI level (otherwise it stays a strip). */
	static void setup(FileChannel ch, ByteOrder order, TiffPyramid.Ifd f) {

		try {
			long[] starts = f.mcuStarts.clone();
			if(f.mcuStartsHigh != null && f.mcuStartsHigh.length == starts.length)
				for(int i = 0; i < starts.length; i++)
					starts[i] |= f.mcuStartsHigh[i] << 32;
			int headerLength = (int)starts[0];
			if(headerLength < 4 || headerLength > (1 << 20))
				return;
			ByteBuffer bb = ByteBuffer.allocate(headerLength);
			while(bb.hasRemaining())
				if(ch.read(bb, f.offsets[0] + bb.position()) < 0)
					return;
			byte[] h = bb.array();
			int pos = 2, sof = -1, ri = 0, maxH = 1, maxV = 1, imgW = 0, imgH = 0;
			boolean sos = false;
			while(pos + 4 <= h.length) {
				if((h[pos] & 255) != 0xff)
					return;
				int marker = h[pos + 1] & 255;
				int len = (h[pos + 2] & 255) << 8 | (h[pos + 3] & 255);
				if(marker == 0xc0 || marker == 0xc1) {
					sof = pos + 5;
					imgH = (h[pos + 5] & 255) << 8 | (h[pos + 6] & 255);
					imgW = (h[pos + 7] & 255) << 8 | (h[pos + 8] & 255);
					int nc = h[pos + 9] & 255;
					for(int k = 0; k < nc; k++) {
						int samp = h[pos + 11 + 3 * k] & 255;
						maxH = Math.max(maxH, samp >> 4);
						maxV = Math.max(maxV, samp & 15);
					}
				} else if(marker == 0xdd)
					ri = (h[pos + 4] & 255) << 8 | (h[pos + 5] & 255);
				else if(marker == 0xda) {
					sos = pos + 2 + len == h.length;
					break;
				}
				pos += 2 + len;
			}
			if(!sos || sof < 0 || ri == 0)
				return;
			/* JPEG sizes have 16 bits: larger levels (over 65535 pixels) have 0 in the SOF, the TIFF has the size */
			if(imgW != f.width || imgH != f.height) {
				imgW = f.width;
				imgH = f.height;
			}
			int mcuW = 8 * maxH, mcuH = 8 * maxV;
			int mcusAcross = (imgW + mcuW - 1) / mcuW, mcusDown = (imgH + mcuH - 1) / mcuH;
			/* A segment must be a rectangle: the restart interval divides the MCUs of a row */
			if(mcusAcross % ri != 0)
				return;
			int across = mcusAcross / ri;
			if((long)across * mcusDown != starts.length)
				return;
			Ndpi d = new Ndpi(h, sof, ri * mcuW, mcuH, across, mcusDown, starts, f.counts[0]);
			f.ndpi = d;
			f.tiled = true;
			f.tileWidth = d.m * d.segW;
			f.tileHeight = d.n * d.segH;
		} catch(IOException | RuntimeException e) {
			f.ndpi = null; // read as a strip
		}
	}

	/** The pixels of the virtual tile (tileX, tileY): its segments as one JPEG. */
	Object readTile(TiffPyramid tiff, TiffPyramid.Ifd f, int tileX, int tileY) throws IOException {

		int c0 = tileX * m, c1 = Math.min(c0 + m, across), r0 = tileY * n, r1 = Math.min(r0 + n, down);
		if(c0 >= c1 || r0 >= r1)
			throw new IOException("No tile " + tileX + ", " + tileY);
		int cols = c1 - c0, rows = r1 - r0;
		/* The scan data of each row of segments is contiguous in the strip */
		byte[][] parts = new byte[rows][];
		long total = header.length + 2;
		for(int r = 0; r < rows; r++) {
			int i0 = (r0 + r) * across + c0, i1 = (r0 + r) * across + c1;
			long a = starts[i0], b = i1 < starts.length ? starts[i1] : stripLength;
			parts[r] = tiff.readBytes(f.offsets[0] + a, (int)(b - a));
			total += b - a;
		}
		byte[] jpeg = new byte[(int)total];
		System.arraycopy(header, 0, jpeg, 0, header.length);
		int h = rows * segH, w = cols * segW;
		jpeg[sof] = (byte)(h >> 8);
		jpeg[sof + 1] = (byte)h;
		jpeg[sof + 2] = (byte)(w >> 8);
		jpeg[sof + 3] = (byte)w;
		int pos = header.length, seq = 0;
		for(int r = 0; r < rows; r++) {
			byte[] p = parts[r];
			int i0 = (r0 + r) * across + c0;
			System.arraycopy(p, 0, jpeg, pos, p.length);
			/* The restart marker at the end of each segment: numbered in the order of the new JPEG */
			for(int c = 0; c < cols; c++, seq++) {
				int i = i0 + c;
				long end = (i + 1 < starts.length ? starts[i + 1] : stripLength) - starts[i0];
				int at = pos + (int)end - 2;
				if(at >= pos && (jpeg[at] & 255) == 0xff && ((jpeg[at + 1] & 255) & 0xf8) == 0xd0)
					jpeg[at + 1] = (byte)(0xd0 + (seq & 7));
			}
			pos += p.length;
		}
		/* The end: a restart marker or the EOI of the strip becomes the EOI */
		if(pos >= header.length + 2 && (jpeg[pos - 2] & 255) == 0xff && (((jpeg[pos - 1] & 255) & 0xf8) == 0xd0 || (jpeg[pos - 1] & 255) == 0xd9)) {
			jpeg[pos - 1] = (byte)0xd9;
			jpeg = java.util.Arrays.copyOf(jpeg, pos);
		} else {
			jpeg[pos] = (byte)0xff;
			jpeg[pos + 1] = (byte)0xd9;
			pos += 2;
			jpeg = java.util.Arrays.copyOf(jpeg, pos);
		}
		return tiff.jpegPixels(f, jpeg, f.tileWidth, f.tileHeight);
	}
}
