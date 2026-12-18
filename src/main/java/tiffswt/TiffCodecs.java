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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.Raster;

/** The decompression of TIFF tiles and strips: LZW, Deflate, PackBits, JPEG and the predictors. */
final class TiffCodecs {

	static final int NONE = 1, LZW = 5, OJPEG = 6, JPEG = 7, DEFLATE = 8, PACKBITS = 32773, DEFLATE_OLD = 32946, JPEG2000_APERIO_1 = 33003,
			JPEG2000_APERIO_2 = 33005, JPEG2000 = 34712, ZSTD = 50000, WEBP = 50001;

	private TiffCodecs() {

	}

	static String name(int compression) {

		switch(compression) {
			case NONE:
				return "none";
			case LZW:
				return "LZW";
			case OJPEG:
				return "old JPEG";
			case JPEG:
				return "JPEG";
			case DEFLATE:
			case DEFLATE_OLD:
				return "Deflate";
			case PACKBITS:
				return "PackBits";
			case JPEG2000_APERIO_1:
			case JPEG2000_APERIO_2:
			case JPEG2000:
				return "JPEG 2000";
			case ZSTD:
				return "Zstandard";
			case WEBP:
				return "WebP";
			default:
				return "compression " + compression;
		}
	}

	static boolean isSupported(int compression) {

		return compression == NONE || compression == LZW || compression == JPEG || compression == DEFLATE || compression == DEFLATE_OLD
				|| compression == PACKBITS;
	}

	/** The decompressed bytes (not for JPEG, see decodeJpeg()); expected: the size of a full tile or strip. */
	static byte[] decompress(int compression, byte[] data, int expected) throws IOException {

		switch(compression) {
			case NONE:
				return data;
			case LZW:
				return lzw(data, expected);
			case DEFLATE:
			case DEFLATE_OLD:
				return inflate(data, expected);
			case PACKBITS:
				return packBits(data, expected);
			default:
				throw new IOException("Unsupported TIFF compression: " + name(compression));
		}
	}

	static byte[] inflate(byte[] data, int expected) throws IOException {

		Inflater inflater = new Inflater();
		inflater.setInput(data);
		byte[] out = new byte[expected];
		try {
			int n = 0;
			while(n < expected && !inflater.finished()) {
				int r = inflater.inflate(out, n, expected - n);
				if(r == 0 && (inflater.needsInput() || inflater.needsDictionary()))
					break;
				n += r;
			}
		} catch(DataFormatException e) {
			throw new IOException("Deflate: " + e.getMessage());
		} finally {
			inflater.end();
		}
		return out;
	}

	static byte[] packBits(byte[] data, int expected) {

		byte[] out = new byte[expected];
		int i = 0, o = 0;
		while(i < data.length && o < expected) {
			int n = data[i++];
			if(n >= 0) {
				int len = Math.min(n + 1, Math.min(expected - o, data.length - i));
				System.arraycopy(data, i, out, o, len);
				i += n + 1;
				o += len;
			} else if(n != -128) {
				int len = Math.min(-n + 1, expected - o);
				byte b = i < data.length ? data[i] : 0;
				i++;
				for(int k = 0; k < len; k++)
					out[o++] = b;
			}
		}
		return out;
	}

	/* TIFF LZW (MSB first, codes of 9 to 12 bits, early change) */
	static byte[] lzw(byte[] data, int expected) {

		byte[] out = new byte[expected];
		int[] prefix = new int[4096];
		byte[] suffix = new byte[4096];
		int[] length = new int[4096];
		byte[] first = new byte[4096];
		for(int i = 0; i < 256; i++) {
			prefix[i] = -1;
			suffix[i] = (byte)i;
			first[i] = (byte)i;
			length[i] = 1;
		}
		int next = 258, bits = 9, old = -1, o = 0;
		long buffer = 0;
		int bufferBits = 0, pos = 0;
		while(o < expected) {
			while(bufferBits < bits && pos < data.length) {
				buffer = (buffer << 8) | (data[pos++] & 255);
				bufferBits += 8;
			}
			if(bufferBits < bits)
				break;
			int code = (int)((buffer >> (bufferBits - bits)) & ((1 << bits) - 1));
			bufferBits -= bits;
			if(code == 257)
				break;
			if(code == 256) {
				next = 258;
				bits = 9;
				old = -1;
				continue;
			}
			int len;
			if(code < next) {
				len = length[code];
				if(old >= 0 && next < 4096) {
					prefix[next] = old;
					suffix[next] = first[code];
					first[next] = first[old];
					length[next] = length[old] + 1;
					next++;
				}
			} else {
				/* code == next: the old string and its first byte */
				if(old < 0 || next >= 4096)
					break;
				prefix[next] = old;
				suffix[next] = first[old];
				first[next] = first[old];
				length[next] = length[old] + 1;
				next++;
				len = length[code];
			}
			/* Write the string of the code backwards */
			int end = Math.min(o + len, expected);
			int c = code;
			for(int k = o + len - 1; k >= o; k--) {
				if(k < end)
					out[k] = suffix[c];
				c = prefix[c];
			}
			o = end;
			old = code;
			if(next + 1 >= (1 << bits) && bits < 12)
				bits++;
		}
		return out;
	}

	/* Horizontal predictor (2) on 8-bit samples: each row, samples per pixel apart */
	static void unpredict8(byte[] b, int width, int rows, int spp) {

		int rowBytes = width * spp;
		for(int y = 0; y < rows; y++) {
			int r = y * rowBytes;
			if(r + rowBytes > b.length)
				break;
			for(int i = spp; i < rowBytes; i++)
				b[r + i] += b[r + i - spp];
		}
	}

	/* Horizontal predictor (2) on 16-bit samples */
	static void unpredict16(short[] s, int width, int rows, int spp) {

		int rowLen = width * spp;
		for(int y = 0; y < rows; y++) {
			int r = y * rowLen;
			if(r + rowLen > s.length)
				break;
			for(int i = spp; i < rowLen; i++)
				s[r + i] += s[r + i - spp];
		}
	}

	/* Horizontal predictor (2) on 32-bit integer samples */
	static void unpredict32(int[] s, int width, int rows, int spp) {

		int rowLen = width * spp;
		for(int y = 0; y < rows; y++) {
			int r = y * rowLen;
			if(r + rowLen > s.length)
				break;
			for(int i = spp; i < rowLen; i++)
				s[r + i] += s[r + i - spp];
		}
	}

	/* Horizontal predictor (2) on 64-bit integer samples */
	static void unpredict64(long[] s, int width, int rows, int spp) {

		int rowLen = width * spp;
		for(int y = 0; y < rows; y++) {
			int r = y * rowLen;
			if(r + rowLen > s.length)
				break;
			for(int i = spp; i < rowLen; i++)
				s[r + i] += s[r + i - spp];
		}
	}

	/* Floating point predictor (3) on 64-bit samples (8 byte planes, see unpredictFloat()) */
	static double[] unpredictDouble(byte[] b, int width, int rows, int spp) {

		int n = width * spp, rowBytes = n * 8;
		double[] out = new double[n * rows];
		byte[] row = new byte[rowBytes];
		for(int y = 0; y < rows; y++) {
			int r = y * rowBytes;
			if(r + rowBytes > b.length)
				break;
			System.arraycopy(b, r, row, 0, rowBytes);
			for(int i = spp; i < rowBytes; i++)
				row[i] += row[i - spp];
			for(int k = 0; k < n; k++) {
				long bits = 0;
				for(int j = 0; j < 8; j++)
					bits = bits << 8 | (row[j * n + k] & 255);
				out[y * n + k] = Double.longBitsToDouble(bits);
			}
		}
		return out;
	}

	/*
	 * Floating point predictor (3): the bytes of a row are differenced (samples per pixel apart)
	 * and stored as byte planes (most significant first). Returns the floats.
	 */
	static float[] unpredictFloat(byte[] b, int width, int rows, int spp) {

		int n = width * spp, rowBytes = n * 4;
		float[] out = new float[n * rows];
		byte[] row = new byte[rowBytes];
		for(int y = 0; y < rows; y++) {
			int r = y * rowBytes;
			if(r + rowBytes > b.length)
				break;
			System.arraycopy(b, r, row, 0, rowBytes);
			for(int i = spp; i < rowBytes; i++)
				row[i] += row[i - spp];
			for(int k = 0; k < n; k++) {
				int bits = (row[k] & 255) << 24 | (row[n + k] & 255) << 16 | (row[2 * n + k] & 255) << 8 | (row[3 * n + k] & 255);
				out[y * n + k] = Float.intBitsToFloat(bits);
			}
		}
		return out;
	}

	/**
	 * Decodes a JPEG tile or strip (with the JPEGTables of the IFD, if any) to its raw
	 * components (no color conversion): a raster of 1 or 3 bands.
	 */
	static Raster decodeJpeg(byte[] tables, byte[] data) throws IOException {

		byte[] stream = data;
		if(tables != null && tables.length > 4) {
			/* The tables without their EOI, the data without its SOI */
			int t = tables.length - 2;
			stream = new byte[t + data.length - 2];
			System.arraycopy(tables, 0, stream, 0, t);
			System.arraycopy(data, 2, stream, t, data.length - 2);
		}
		Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("jpeg");
		if(!readers.hasNext())
			throw new IOException("No JPEG decoder");
		ImageReader reader = readers.next();
		try(ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(stream))) {
			reader.setInput(in);
			return reader.readRaster(0, null);
		} finally {
			reader.dispose();
		}
	}
}
