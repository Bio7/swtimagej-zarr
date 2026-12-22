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
package jpegswt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import fitsswt.FitsSource;
import ij.IJ;

/**
 * A baseline JPEG decoder for large images: the image is never decoded as a whole. An index
 * (the entry point of each row of MCUs: the byte, the bits not yet used, the DC predictors) is
 * built once (without restart markers: one pass over the entropy-coded data, Huffman decoding
 * only; with restart markers: a scan for the markers). Then any band of MCU rows can be decoded
 * on its own, like a strip of a TIFF.
 * <p>
 * Supported: baseline and extended sequential Huffman JPEG, 8 bit, 1 (gray) or 3 components
 * (YCbCr or RGB), one interleaved scan, any sampling factors. The IDCT (integer), the upsampling
 * of the chroma (triangle filter for 2:1 and 2:2) and the color conversion are those of libjpeg
 * (as in ImageIO). Not supported: progressive, lossless, arithmetic coding, 12 bit, CMYK
 * ({@link Unsupported}).
 */
public final class JpegDecoder {

	/** A JPEG that this decoder can't read (e.g. progressive): another reader may. */
	public static final class Unsupported extends IOException {

		private static final long serialVersionUID = 1L;

		Unsupported(String message) {

			super(message);
		}
	}

	/* The zigzag order: the natural index of the i-th coefficient */
	static final int[] NATURAL = {0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29,
			22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
			// extra entries for corrupt data (k > 63)
			63, 63, 63, 63, 63, 63, 63, 63, 63, 63, 63, 63, 63, 63, 63, 63};
	private final FitsSource src;
	private int width, height, nc, maxH = 1, maxV = 1, ri, precision;
	private int[] compId, hs, vs, tq, td, ta;
	private final int[][] quant = new int[4][];
	private final Huff[] dcTables = new Huff[4], acTables = new Huff[4];
	private boolean jfif, rgb, progressive;
	private int adobeTransform = -1;
	private long scanStart;
	private int mcusX, mcusY, mcuW, mcuH;
	/* Per component: the width and height of its samples, the width of its plane in blocks, the upsampling */
	private int[] compW, compH, blocksW, method;
	private static final int FULL = 0, H2V1 = 1, H2V2 = 2, REPLICATE = 3;
	/* The entry point of each MCU row (after index()) */
	private Entry[] entries;
	private String comment;

	private JpegDecoder(FitsSource src) {

		this.src = src;
	}

	/** Reads the header (up to the start of the scan). */
	public static JpegDecoder read(FitsSource src) throws IOException {

		JpegDecoder d = new JpegDecoder(src);
		d.parseHeader();
		return d;
	}

	public int getWidth() {

		return width;
	}

	public int getHeight() {

		return height;
	}

	/** 1 (gray) or 3 (color). */
	public int getComponents() {

		return nc;
	}

	public int getMcuHeight() {

		return mcuH;
	}

	public int getMcuRows() {

		return mcusY;
	}

	public int getRestartInterval() {

		return ri;
	}

	/** A short description (size, sampling, restart interval). */
	public String describe() {

		StringBuilder s = new StringBuilder("JPEG " + width + " x " + height + ", " + (nc == 1 ? "gray" : rgb ? "RGB" : "YCbCr"));
		if(nc == 3)
			s.append(" ").append(hs[0]).append("x").append(vs[0]).append(",").append(hs[1]).append("x").append(vs[1]).append(",").append(hs[2]).append("x").append(vs[2]);
		s.append(ri > 0 ? ", restart interval " + ri + " MCUs" : ", no restart markers");
		if(comment != null)
			s.append("\nComment: ").append(comment);
		return s.toString();
	}

	/* ---------------------------------------------------------------- header */
	private void parseHeader() throws IOException {

		Bytes in = new Bytes(src, 0, 1 << 16);
		if(in.next() != 0xff || in.next() != 0xd8)
			throw new IOException("Not a JPEG file: " + src.getName());
		while(true) {
			int m = nextMarker(in);
			if(m < 0)
				throw new IOException("No image data in " + src.getName());
			if(m == 0xd8 || m == 0x01 || (m >= 0xd0 && m <= 0xd7))
				continue;
			if(m == 0xd9)
				throw new IOException("No image data in " + src.getName());
			int len = in.next() << 8 | in.next();
			if(len < 2)
				throw new IOException("Corrupt JPEG marker " + Integer.toHexString(m));
			byte[] seg = in.read(len - 2);
			switch(m) {
				case 0xdb:
					dqt(seg);
					break;
				case 0xc4:
					dht(seg);
					break;
				case 0xc0:
				case 0xc1:
					sof(seg);
					break;
				case 0xc2:
				case 0xc6:
				case 0xca:
				case 0xce:
					progressive = true;
					throw new Unsupported("Progressive JPEG");
				case 0xc3:
				case 0xc7:
				case 0xcb:
				case 0xcf:
					throw new Unsupported("Lossless JPEG");
				case 0xc5:
				case 0xc9:
				case 0xcd:
					throw new Unsupported("Arithmetic coded JPEG");
				case 0xdd:
					ri = (seg[0] & 255) << 8 | (seg[1] & 255);
					break;
				case 0xe0:
					if(seg.length >= 5 && new String(seg, 0, 5, StandardCharsets.ISO_8859_1).equals("JFIF\0"))
						jfif = true;
					break;
				case 0xee:
					if(seg.length >= 12 && new String(seg, 0, 5, StandardCharsets.ISO_8859_1).equals("Adobe"))
						adobeTransform = seg[11] & 255;
					break;
				case 0xfe:
					if(comment == null)
						comment = new String(seg, 0, Math.min(seg.length, 200), StandardCharsets.ISO_8859_1).trim();
					break;
				case 0xda:
					sos(seg);
					scanStart = in.pos();
					setup();
					return;
				default:
			}
		}
	}

	/* The next marker (skipping fill bytes and anything else), -1 at the end */
	private static int nextMarker(Bytes in) {

		int b;
		do {
			b = in.next();
			if(b < 0)
				return -1;
		} while(b != 0xff);
		do {
			b = in.next();
		} while(b == 0xff);
		return b;
	}

	private void dqt(byte[] s) throws IOException {

		int p = 0;
		while(p < s.length) {
			int pq = (s[p] & 255) >> 4, t = s[p] & 15;
			p++;
			if(t > 3)
				throw new IOException("Corrupt JPEG: quantization table " + t);
			int[] q = new int[64];
			for(int i = 0; i < 64; i++) {
				q[NATURAL[i]] = pq == 0 ? s[p] & 255 : (s[p] & 255) << 8 | (s[p + 1] & 255);
				p += pq == 0 ? 1 : 2;
			}
			quant[t] = q;
		}
	}

	private void dht(byte[] s) throws IOException {

		int p = 0;
		while(p < s.length) {
			int tc = (s[p] & 255) >> 4, th = s[p] & 15;
			p++;
			if(th > 3 || tc > 1)
				throw new IOException("Corrupt JPEG: Huffman table " + tc + "/" + th);
			int[] bits = new int[17];
			int n = 0;
			for(int i = 1; i <= 16; i++) {
				bits[i] = s[p++] & 255;
				n += bits[i];
			}
			if(n > 256)
				throw new IOException("Corrupt JPEG: Huffman table with " + n + " codes");
			byte[] vals = java.util.Arrays.copyOfRange(s, p, p + n);
			p += n;
			(tc == 0 ? dcTables : acTables)[th] = new Huff(bits, vals);
		}
	}

	private void sof(byte[] s) throws IOException {

		precision = s[0] & 255;
		height = (s[1] & 255) << 8 | (s[2] & 255);
		width = (s[3] & 255) << 8 | (s[4] & 255);
		nc = s[5] & 255;
		if(precision != 8)
			throw new Unsupported(precision + "-bit JPEG");
		if(height == 0)
			throw new Unsupported("JPEG with the height after the scan (DNL)");
		if(nc != 1 && nc != 3)
			throw new Unsupported("JPEG with " + nc + " components" + (nc == 4 ? " (CMYK)" : ""));
		compId = new int[nc];
		hs = new int[nc];
		vs = new int[nc];
		tq = new int[nc];
		td = new int[nc];
		ta = new int[nc];
		for(int i = 0; i < nc; i++) {
			compId[i] = s[6 + i * 3] & 255;
			hs[i] = (s[7 + i * 3] & 255) >> 4;
			vs[i] = s[7 + i * 3] & 15;
			tq[i] = s[8 + i * 3] & 3;
			if(hs[i] < 1 || hs[i] > 4 || vs[i] < 1 || vs[i] > 4)
				throw new IOException("Corrupt JPEG: sampling factors " + hs[i] + "x" + vs[i]);
		}
	}

	private void sos(byte[] s) throws IOException {

		if(compId == null)
			throw new IOException("Corrupt JPEG: scan before the frame header");
		int ns = s[0] & 255;
		if(ns != nc)
			throw new Unsupported("JPEG with one scan per component (not interleaved)");
		for(int i = 0; i < ns; i++) {
			int id = s[1 + i * 2] & 255, t = s[2 + i * 2] & 255;
			int c = -1;
			for(int k = 0; k < nc; k++)
				if(compId[k] == id)
					c = k;
			if(c < 0)
				throw new IOException("Corrupt JPEG: unknown component " + id + " in the scan");
			td[c] = t >> 4 & 3;
			ta[c] = t & 3;
		}
		for(int c = 0; c < nc; c++) {
			if(quant[tq[c]] == null)
				throw new IOException("Corrupt JPEG: no quantization table " + tq[c]);
			if(dcTables[td[c]] == null || acTables[ta[c]] == null)
				throw new Unsupported("JPEG without Huffman tables");
		}
	}

	private void setup() {

		if(nc == 1) {
			hs[0] = vs[0] = 1; // a single component: one block per MCU (not interleaved)
		}
		for(int c = 0; c < nc; c++) {
			maxH = Math.max(maxH, hs[c]);
			maxV = Math.max(maxV, vs[c]);
		}
		mcuW = 8 * maxH;
		mcuH = 8 * maxV;
		mcusX = (width + mcuW - 1) / mcuW;
		mcusY = (height + mcuH - 1) / mcuH;
		compW = new int[nc];
		compH = new int[nc];
		blocksW = new int[nc];
		method = new int[nc];
		for(int c = 0; c < nc; c++) {
			compW[c] = (int)(((long)width * hs[c] + maxH - 1) / maxH);
			compH[c] = (int)(((long)height * vs[c] + maxV - 1) / maxV);
			blocksW[c] = mcusX * hs[c];
			if(hs[c] == maxH && vs[c] == maxV)
				method[c] = FULL;
			else if(hs[c] * 2 == maxH && vs[c] == maxV && compW[c] > 2)
				method[c] = H2V1;
			else if(hs[c] * 2 == maxH && vs[c] * 2 == maxV && compW[c] > 2)
				method[c] = H2V2;
			else
				method[c] = REPLICATE;
		}
		/* As ImageIO: JFIF is YCbCr, Adobe with transform 0 is RGB, else the component ids R, G, B */
		if(nc == 3)
			rgb = !jfif && (adobeTransform == 0 || adobeTransform < 0 && compId[0] == 'R' && compId[1] == 'G' && compId[2] == 'B');
	}

	/* ---------------------------------------------------------------- index */
	/* The state of the entropy decoder at the start of an MCU row */
	private static final class Entry {

		long pos; // the next byte
		long buf;
		int cnt;
		boolean marker;
		int[] dc;
		int toGo; // MCUs until the next restart marker
		int skip; // MCUs to decode (and drop) before the row starts (restart markers)
	}

	/** Builds the index of the MCU rows (once; the whole entropy-coded data is read). */
	public synchronized void index() throws IOException {

		if(entries != null)
			return;
		long t0 = System.currentTimeMillis();
		Entry[] e = ri > 0 ? indexRestarts() : indexHuffman();
		IJ.showProgress(1.0);
		IJ.showStatus("JPEG index in " + (System.currentTimeMillis() - t0) / 1000.0 + " s");
		entries = e;
	}

	/* Without restart markers: Huffman decoding of all MCUs (no IDCT) */
	private Entry[] indexHuffman() throws IOException {

		Entry[] e = new Entry[mcusY];
		Scan s = new Scan(new Bytes(src, scanStart, 4 << 20));
		int[] coef = new int[64];
		for(int r = 0; r < mcusY; r++) {
			e[r] = s.entry();
			for(int mx = 0; mx < mcusX; mx++) {
				s.mcu();
				for(int c = 0; c < nc; c++)
					for(int b = hs[c] * vs[c]; b > 0; b--)
						s.block(c, coef, false);
			}
			if((r & 15) == 0) {
				IJ.showStatus("Indexing the JPEG: row " + (long)r * mcuH + "/" + height);
				IJ.showProgress(r, mcusY);
			}
		}
		return e;
	}

	/* With restart markers: the positions of the intervals in which the MCU rows start */
	private Entry[] indexRestarts() throws IOException {

		Entry[] e = new Entry[mcusY];
		long[] need = new long[mcusY];
		for(int r = 0; r < mcusY; r++)
			need[r] = (long)r * mcusX / ri;
		long[] starts = new long[mcusY];
		java.util.Arrays.fill(starts, -1);
		int k = 0;
		while(k < mcusY && need[k] == 0)
			starts[k++] = scanStart;
		long length = src.length(), p = scanStart, count = 0;
		boolean ff = false;
		final int chunk = 8 << 20;
		outer: while(p < length && k < mcusY) {
			int n = (int)Math.min(chunk, length - p);
			byte[] b = src.read(p, n);
			for(int i = 0; i < n; i++) {
				int v = b[i] & 255;
				if(ff) {
					if(v == 0xff)
						continue;
					ff = false;
					if(v >= 0xd0 && v <= 0xd7) {
						count++;
						while(k < mcusY && need[k] == count)
							starts[k++] = p + i + 1;
					} else if(v != 0)
						break outer; // EOI or another marker: the end of the scan
				} else if(v == 0xff)
					ff = true;
			}
			p += n;
			IJ.showStatus("Indexing the JPEG (restart markers): " + (p - scanStart) / (1 << 20) + " MB");
			IJ.showProgress((double)(p - scanStart) / (length - scanStart));
		}
		for(int r = 0; r < mcusY; r++) {
			Entry x = new Entry();
			x.pos = starts[r];
			x.dc = new int[nc];
			x.toGo = ri;
			x.skip = (int)((long)r * mcusX - need[r] * ri);
			e[r] = x;
		}
		return e;
	}

	/**
	 * A preview in 1/8 of the size (ceil(width / 8) x ceil(height / 8)): the means of the 8 x 8
	 * blocks (the DC coefficients) of one pass through the data (Huffman decoding only, no IDCT).
	 * byte[] (gray) or int[] (RGB). Builds the index of the MCU rows if it is not built.
	 */
	public synchronized Object decodeDc() throws IOException {

		boolean buildIndex = entries == null && ri == 0;
		Entry[] e = buildIndex ? new Entry[mcusY] : null;
		int[] rowsC = new int[nc];
		byte[][] planes = new byte[nc][];
		for(int c = 0; c < nc; c++) {
			rowsC[c] = mcusY * vs[c];
			planes[c] = new byte[blocksW[c] * rowsC[c]];
		}
		Scan s = new Scan(new Bytes(src, scanStart, 4 << 20));
		int[] coef = new int[64];
		for(int r = 0; r < mcusY; r++) {
			if(buildIndex)
				e[r] = s.entry();
			for(int mx = 0; mx < mcusX; mx++) {
				s.mcu();
				for(int c = 0; c < nc; c++) {
					int q0 = quant[tq[c]][0];
					for(int by = 0; by < vs[c]; by++)
						for(int bx = 0; bx < hs[c]; bx++) {
							s.block(c, coef, false);
							/* The mean of the block: DC * q / 8 + 128 */
							int v = (int)Math.round(s.dc[c] * q0 / 8.0) + 128;
							planes[c][(r * vs[c] + by) * blocksW[c] + mx * hs[c] + bx] = (byte)(v < 0 ? 0 : v > 255 ? 255 : v);
						}
				}
			}
			if((r & 15) == 0) {
				IJ.showStatus("Reading the JPEG preview: row " + (long)r * mcuH + "/" + height);
				IJ.showProgress(r, mcusY);
			}
		}
		IJ.showProgress(1.0);
		if(buildIndex)
			entries = e;
		int ow = (width + 7) / 8, oh = (height + 7) / 8;
		/* The block of component c which covers the output pixel */
		int[][] colOf = new int[nc][ow];
		for(int c = 0; c < nc; c++)
			for(int x = 0; x < ow; x++)
				colOf[c][x] = Math.min(blocksW[c] - 1, x * hs[c] / maxH);
		if(nc == 1) {
			byte[] out = new byte[ow * oh];
			for(int y = 0; y < oh; y++)
				System.arraycopy(planes[0], y * blocksW[0], out, y * ow, ow);
			return out;
		}
		int[] out = new int[ow * oh];
		for(int y = 0; y < oh; y++) {
			int p0 = Math.min(rowsC[0] - 1, y * vs[0] / maxV) * blocksW[0];
			int p1 = Math.min(rowsC[1] - 1, y * vs[1] / maxV) * blocksW[1];
			int p2 = Math.min(rowsC[2] - 1, y * vs[2] / maxV) * blocksW[2];
			for(int x = 0; x < ow; x++) {
				int a = planes[0][p0 + colOf[0][x]] & 255, b = planes[1][p1 + colOf[1][x]] & 255, d = planes[2][p2 + colOf[2][x]] & 255;
				if(rgb)
					out[y * ow + x] = 0xff000000 | a << 16 | b << 8 | d;
				else {
					int r = clamp(a + CR_R[d]), g = clamp(a + ((CB_G[b] + CR_G[d]) >> 16)), bl = clamp(a + CB_B[b]);
					out[y * ow + x] = 0xff000000 | r << 16 | g << 8 | bl;
				}
			}
		}
		return out;
	}

	/* ---------------------------------------------------------------- decoding */
	/**
	 * Decodes the image rows of the MCU rows r0 - r1 (exclusive): byte[] (gray) or int[] (RGB),
	 * width x (min(height, r1 * mcuHeight) - r0 * mcuHeight).
	 */
	public Object decode(int r0, int r1) throws IOException {

		if(entries == null)
			index();
		boolean context = false;
		for(int c = 0; c < nc; c++)
			context |= method[c] == H2V2;
		int rs = context ? Math.max(0, r0 - 1) : r0, re = context ? Math.min(mcusY, r1 + 1) : r1;
		Entry e = entries[rs];
		int y0 = r0 * mcuH, y1 = Math.min(height, r1 * mcuH), rows = y1 - y0;
		/* The planes of the components (whole blocks) */
		byte[][] planes = new byte[nc][];
		int[] stride = new int[nc];
		for(int c = 0; c < nc; c++) {
			stride[c] = blocksW[c] * 8;
			planes[c] = new byte[stride[c] * (re - rs) * vs[c] * 8];
		}
		if(e.pos >= 0) {
			long end = re < mcusY && entries[re].pos > e.pos ? entries[re].pos : e.pos + (long)(re - rs) * mcusX * 64 * nc;
			Scan s = new Scan(new Bytes(src, e.pos, (int)Math.min(64 << 20, Math.max(1 << 16, end - e.pos + (1 << 16)))));
			s.resume(e);
			int[] coef = new int[64];
			for(int i = 0; i < e.skip; i++) {
				s.mcu();
				for(int c = 0; c < nc; c++)
					for(int b = hs[c] * vs[c]; b > 0; b--)
						s.block(c, coef, false);
			}
			int[] ws = new int[64];
			for(int r = rs; r < re; r++)
				for(int mx = 0; mx < mcusX; mx++) {
					s.mcu();
					for(int c = 0; c < nc; c++) {
						int[] q = quant[tq[c]];
						for(int by = 0; by < vs[c]; by++)
							for(int bx = 0; bx < hs[c]; bx++) {
								s.block(c, coef, true);
								int off = ((r - rs) * vs[c] * 8 + by * 8) * stride[c] + (mx * hs[c] + bx) * 8;
								idct(coef, q, ws, planes[c], off, stride[c]);
							}
					}
				}
		}
		/* Upsampling and color conversion */
		if(nc == 1) {
			byte[] out = new byte[width * rows];
			for(int y = 0; y < rows; y++)
				System.arraycopy(planes[0], (y0 + y - rs * mcuH) * stride[0], out, y * width, width);
			return out;
		}
		int[] out = new int[width * rows];
		byte[][] row = new byte[3][width + 2];
		for(int y = y0; y < y1; y++) {
			for(int c = 0; c < 3; c++)
				upsample(c, planes[c], stride[c], rs, y, row[c]);
			int o = (y - y0) * width;
			byte[] a = row[0], b = row[1], d = row[2];
			if(rgb)
				for(int x = 0; x < width; x++)
					out[o + x] = 0xff000000 | (a[x] & 255) << 16 | (b[x] & 255) << 8 | (d[x] & 255);
			else
				for(int x = 0; x < width; x++) {
					int yy = a[x] & 255, cb = b[x] & 255, cr = d[x] & 255;
					int r = clamp(yy + CR_R[cr]), g = clamp(yy + ((CB_G[cb] + CR_G[cr]) >> 16)), bl = clamp(yy + CB_B[cb]);
					out[o + x] = 0xff000000 | r << 16 | g << 8 | bl;
				}
		}
		return out;
	}

	private static int clamp(int v) {

		return v < 0 ? 0 : v > 255 ? 255 : v;
	}

	/* The samples of component c for the image row y (as libjpeg: fancy upsampling for 2:1 and 2:2) */
	private void upsample(int c, byte[] plane, int stride, int rs, int y, byte[] out) {

		int base = rs * vs[c] * 8; // the first component row in the plane
		int w = compW[c];
		switch(method[c]) {
			case FULL:
				System.arraycopy(plane, (y - base) * stride, out, 0, width);
				return;
			case H2V1: {
				int p = (y - base) * stride;
				int v = plane[p] & 255;
				out[0] = (byte)v;
				out[1] = (byte)((v * 3 + (plane[p + 1] & 255) + 2) >> 2);
				for(int i = 1; i < w - 1; i++) {
					int t = (plane[p + i] & 255) * 3;
					out[2 * i] = (byte)((t + (plane[p + i - 1] & 255) + 1) >> 2);
					out[2 * i + 1] = (byte)((t + (plane[p + i + 1] & 255) + 2) >> 2);
				}
				v = plane[p + w - 1] & 255;
				out[2 * w - 2] = (byte)((v * 3 + (plane[p + w - 2] & 255) + 1) >> 2);
				out[2 * w - 1] = (byte)v;
				return;
			}
			case H2V2: {
				int cy = y >> 1;
				int ny = (y & 1) == 0 ? Math.max(0, cy - 1) : Math.min(compH[c] - 1, cy + 1);
				int p0 = (cy - base) * stride, p1 = (ny - base) * stride;
				int thisSum = (plane[p0] & 255) * 3 + (plane[p1] & 255);
				int nextSum = (plane[p0 + 1] & 255) * 3 + (plane[p1 + 1] & 255);
				out[0] = (byte)((thisSum * 4 + 8) >> 4);
				out[1] = (byte)((thisSum * 3 + nextSum + 7) >> 4);
				int lastSum = thisSum;
				thisSum = nextSum;
				for(int i = 2; i < w; i++) {
					nextSum = (plane[p0 + i] & 255) * 3 + (plane[p1 + i] & 255);
					out[2 * i - 2] = (byte)((thisSum * 3 + lastSum + 8) >> 4);
					out[2 * i - 1] = (byte)((thisSum * 3 + nextSum + 7) >> 4);
					lastSum = thisSum;
					thisSum = nextSum;
				}
				out[2 * w - 2] = (byte)((thisSum * 3 + lastSum + 8) >> 4);
				out[2 * w - 1] = (byte)((thisSum * 4 + 7) >> 4);
				return;
			}
			default: {
				int fx = maxH / hs[c], fy = maxV / vs[c];
				int p = (y / fy - base) * stride;
				for(int x = 0; x < width; x++)
					out[x] = plane[p + x / fx];
			}
		}
	}

	/* YCbCr to RGB as libjpeg (jdcolor.c) */
	private static final int[] CR_R = new int[256], CB_B = new int[256], CR_G = new int[256], CB_G = new int[256];
	static {
		for(int i = 0; i < 256; i++) {
			int x = i - 128;
			CR_R[i] = (91881 * x + 32768) >> 16;
			CB_B[i] = (116130 * x + 32768) >> 16;
			CR_G[i] = -46802 * x;
			CB_G[i] = -22554 * x + 32768;
		}
	}

	/* The integer IDCT of libjpeg (jidctint.c, "islow"): coef in natural order, q the quantization */
	private static final int CONST_BITS = 13, PASS1_BITS = 2;
	private static final int F_0_298 = 2446, F_0_390 = 3196, F_0_541 = 4433, F_0_765 = 6270, F_0_899 = 7373, F_1_175 = 9633, F_1_501 = 12299, F_1_847 = 15137,
			F_1_961 = 16069, F_2_053 = 16819, F_2_562 = 20995, F_3_072 = 25172;

	static void idct(int[] in, int[] q, int[] ws, byte[] out, int off, int stride) {

		for(int col = 0; col < 8; col++) {
			if(in[col + 8] == 0 && in[col + 16] == 0 && in[col + 24] == 0 && in[col + 32] == 0 && in[col + 40] == 0 && in[col + 48] == 0 && in[col + 56] == 0) {
				int dc = in[col] * q[col] << PASS1_BITS;
				for(int k = 0; k < 64; k += 8)
					ws[col + k] = dc;
				continue;
			}
			int z2 = in[col + 16] * q[col + 16], z3 = in[col + 48] * q[col + 48];
			int z1 = (z2 + z3) * F_0_541;
			int tmp2 = z1 + z3 * -F_1_847;
			int tmp3 = z1 + z2 * F_0_765;
			z2 = in[col] * q[col];
			z3 = in[col + 32] * q[col + 32];
			int tmp0 = (z2 + z3) << CONST_BITS;
			int tmp1 = (z2 - z3) << CONST_BITS;
			int tmp10 = tmp0 + tmp3, tmp13 = tmp0 - tmp3, tmp11 = tmp1 + tmp2, tmp12 = tmp1 - tmp2;
			tmp0 = in[col + 56] * q[col + 56];
			tmp1 = in[col + 40] * q[col + 40];
			tmp2 = in[col + 24] * q[col + 24];
			tmp3 = in[col + 8] * q[col + 8];
			z1 = tmp0 + tmp3;
			z2 = tmp1 + tmp2;
			z3 = tmp0 + tmp2;
			int z4 = tmp1 + tmp3;
			int z5 = (z3 + z4) * F_1_175;
			tmp0 *= F_0_298;
			tmp1 *= F_2_053;
			tmp2 *= F_3_072;
			tmp3 *= F_1_501;
			z1 *= -F_0_899;
			z2 *= -F_2_562;
			z3 *= -F_1_961;
			z4 *= -F_0_390;
			z3 += z5;
			z4 += z5;
			tmp0 += z1 + z3;
			tmp1 += z2 + z4;
			tmp2 += z2 + z3;
			tmp3 += z1 + z4;
			final int s = CONST_BITS - PASS1_BITS, h = 1 << (s - 1);
			ws[col] = (tmp10 + tmp3 + h) >> s;
			ws[col + 56] = (tmp10 - tmp3 + h) >> s;
			ws[col + 8] = (tmp11 + tmp2 + h) >> s;
			ws[col + 48] = (tmp11 - tmp2 + h) >> s;
			ws[col + 16] = (tmp12 + tmp1 + h) >> s;
			ws[col + 40] = (tmp12 - tmp1 + h) >> s;
			ws[col + 24] = (tmp13 + tmp0 + h) >> s;
			ws[col + 32] = (tmp13 - tmp0 + h) >> s;
		}
		final int s = CONST_BITS + PASS1_BITS + 3, h = 1 << (s - 1);
		for(int row = 0; row < 8; row++) {
			int w = row * 8, o = off + row * stride;
			if(ws[w + 1] == 0 && ws[w + 2] == 0 && ws[w + 3] == 0 && ws[w + 4] == 0 && ws[w + 5] == 0 && ws[w + 6] == 0 && ws[w + 7] == 0) {
				byte v = range((ws[w] + (1 << (PASS1_BITS + 2))) >> (PASS1_BITS + 3));
				for(int k = 0; k < 8; k++)
					out[o + k] = v;
				continue;
			}
			int z2 = ws[w + 2], z3 = ws[w + 6];
			int z1 = (z2 + z3) * F_0_541;
			int tmp2 = z1 + z3 * -F_1_847;
			int tmp3 = z1 + z2 * F_0_765;
			int tmp0 = (ws[w] + ws[w + 4]) << CONST_BITS;
			int tmp1 = (ws[w] - ws[w + 4]) << CONST_BITS;
			int tmp10 = tmp0 + tmp3, tmp13 = tmp0 - tmp3, tmp11 = tmp1 + tmp2, tmp12 = tmp1 - tmp2;
			tmp0 = ws[w + 7];
			tmp1 = ws[w + 5];
			tmp2 = ws[w + 3];
			tmp3 = ws[w + 1];
			z1 = tmp0 + tmp3;
			z2 = tmp1 + tmp2;
			z3 = tmp0 + tmp2;
			int z4 = tmp1 + tmp3;
			int z5 = (z3 + z4) * F_1_175;
			tmp0 *= F_0_298;
			tmp1 *= F_2_053;
			tmp2 *= F_3_072;
			tmp3 *= F_1_501;
			z1 *= -F_0_899;
			z2 *= -F_2_562;
			z3 *= -F_1_961;
			z4 *= -F_0_390;
			z3 += z5;
			z4 += z5;
			tmp0 += z1 + z3;
			tmp1 += z2 + z4;
			tmp2 += z2 + z3;
			tmp3 += z1 + z4;
			out[o] = range((tmp10 + tmp3 + h) >> s);
			out[o + 7] = range((tmp10 - tmp3 + h) >> s);
			out[o + 1] = range((tmp11 + tmp2 + h) >> s);
			out[o + 6] = range((tmp11 - tmp2 + h) >> s);
			out[o + 2] = range((tmp12 + tmp1 + h) >> s);
			out[o + 5] = range((tmp12 - tmp1 + h) >> s);
			out[o + 3] = range((tmp13 + tmp0 + h) >> s);
			out[o + 4] = range((tmp13 - tmp0 + h) >> s);
		}
	}

	/* The range limit of libjpeg after the IDCT: 10 bits (wrapping), centered, clamped */
	private static byte range(int x) {

		int v = ((x & 1023) ^ 512) - 512 + 128;
		return (byte)(v < 0 ? 0 : v > 255 ? 255 : v);
	}

	/* ---------------------------------------------------------------- entropy decoding */
	/* A Huffman table: lookup of codes up to 9 bits, longer codes as in libjpeg */
	static final class Huff {

		final byte[] lookLen = new byte[512], lookVal = new byte[512];
		final int[] maxcode = new int[18], valptr = new int[17], mincode = new int[17];
		final byte[] vals;

		Huff(int[] bits, byte[] vals) {

			this.vals = vals;
			int code = 0, k = 0;
			for(int l = 1; l <= 16; l++) {
				valptr[l] = k;
				mincode[l] = code;
				if(l <= 9)
					for(int i = 0; i < bits[l]; i++) {
						int c = (code + i) << (9 - l);
						for(int j = 0; j < 1 << (9 - l); j++) {
							lookLen[c + j] = (byte)l;
							lookVal[c + j] = vals[k + i];
						}
					}
				code += bits[l];
				k += bits[l];
				maxcode[l] = bits[l] > 0 ? code - 1 : -1;
				code <<= 1;
			}
			maxcode[17] = Integer.MAX_VALUE;
		}
	}

	/* The entropy decoder (one per thread) */
	private final class Scan {

		final Bytes in;
		long buf;
		int cnt;
		boolean marker;
		final int[] dc = new int[nc];
		int toGo = ri;

		Scan(Bytes in) {

			this.in = in;
		}

		Entry entry() {

			Entry e = new Entry();
			e.pos = in.pos();
			e.buf = buf;
			e.cnt = cnt;
			e.marker = marker;
			e.dc = dc.clone();
			e.toGo = toGo;
			return e;
		}

		void resume(Entry e) {

			in.seek(e.pos);
			buf = e.buf;
			cnt = e.cnt;
			marker = e.marker;
			System.arraycopy(e.dc, 0, dc, 0, nc);
			toGo = e.toGo;
		}

		private void fill() {

			while(cnt <= 48) {
				int b = 0;
				if(!marker) {
					b = in.next();
					if(b < 0) {
						marker = true;
						b = 0;
					} else if(b == 0xff) {
						int n = in.peek();
						if(n == 0)
							in.next();
						else {
							marker = true; // a marker: not consumed, zeros from here on
							in.seek(in.pos() - 1);
							b = 0;
						}
					}
				}
				buf = buf << 8 | b;
				cnt += 8;
			}
		}

		private int bits(int n) {

			if(cnt < n)
				fill();
			cnt -= n;
			return (int)(buf >>> cnt) & ((1 << n) - 1);
		}

		private int decode(Huff h) {

			if(cnt < 16)
				fill();
			int look = (int)(buf >>> (cnt - 9)) & 511;
			int len = h.lookLen[look];
			if(len != 0) {
				cnt -= len;
				return h.lookVal[look] & 255;
			}
			int l = 10;
			int code = (int)(buf >>> (cnt - 10)) & 1023;
			while(l <= 16 && code > h.maxcode[l]) {
				l++;
				code = (int)(buf >>> (cnt - l)) & ((1 << l) - 1);
			}
			if(l > 16) { // corrupt data
				cnt -= 16;
				return 0;
			}
			cnt -= l;
			int i = h.valptr[l] + code - h.mincode[l];
			return i < h.vals.length ? h.vals[i] & 255 : 0;
		}

		/* At a restart marker: the bits left are dropped, the marker read, the predictors reset */
		private void restart() {

			cnt = 0;
			buf = 0;
			marker = false;
			int b = in.next();
			while(b >= 0 && b != 0xff)
				b = in.next();
			while(b == 0xff)
				b = in.next();
			java.util.Arrays.fill(dc, 0);
		}

		/* Before each MCU: the restart marker at the end of an interval */
		void mcu() {

			if(ri > 0) {
				if(toGo == 0) {
					restart();
					toGo = ri;
				}
				toGo--;
			}
		}

		/* One block of component c (store: the coefficients in natural order into coef, else skipped) */
		void block(int c, int[] coef, boolean store) {

			int t = decode(dcTables[td[c]]);
			int diff = t == 0 ? 0 : extend(bits(t), t);
			dc[c] += diff;
			Huff ac = acTables[ta[c]];
			if(store) {
				java.util.Arrays.fill(coef, 0);
				coef[0] = dc[c];
				for(int k = 1; k < 64;) {
					int rs = decode(ac);
					int r = rs >> 4, s = rs & 15;
					if(s != 0) {
						k += r;
						coef[NATURAL[k]] = extend(bits(s), s);
						k++;
					} else if(r == 15)
						k += 16;
					else
						break;
				}
			} else
				for(int k = 1; k < 64;) {
					int rs = decode(ac);
					int r = rs >> 4, s = rs & 15;
					if(s != 0) {
						k += r + 1;
						if(cnt < s)
							fill();
						cnt -= s;
					} else if(r == 15)
						k += 16;
					else
						break;
				}
		}
	}

	private static int extend(int v, int t) {

		return v < 1 << (t - 1) ? v - (1 << t) + 1 : v;
	}

	/* ---------------------------------------------------------------- bytes */
	/* Buffered reading of the source from a position (chunks of the given size) */
	static final class Bytes {

		private final FitsSource src;
		private final long length;
		private final int chunk;
		private byte[] b = new byte[0];
		private long start;
		private int i, n;

		Bytes(FitsSource src, long pos, int chunk) {

			this.src = src;
			this.length = src.length();
			this.chunk = chunk;
			this.start = pos;
		}

		long pos() {

			return start + i;
		}

		void seek(long p) {

			if(p >= start && p <= start + n)
				i = (int)(p - start);
			else {
				start = p;
				i = n = 0;
			}
		}

		private boolean refill() {

			long p = start + i;
			if(p >= length)
				return false;
			int k = (int)Math.min(chunk, length - p);
			try {
				b = src.read(p, k);
			} catch(IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
			start = p;
			i = 0;
			n = k;
			return true;
		}

		int next() {

			if(i >= n && !refill())
				return -1;
			return b[i++] & 255;
		}

		int peek() {

			if(i >= n && !refill())
				return -1;
			return b[i] & 255;
		}

		byte[] read(int len) throws IOException {

			byte[] out = new byte[len];
			for(int k = 0; k < len; k++) {
				int v = next();
				if(v < 0)
					throw new IOException("Unexpected end of the JPEG file");
				out[k] = (byte)v;
			}
			return out;
		}
	}
}
