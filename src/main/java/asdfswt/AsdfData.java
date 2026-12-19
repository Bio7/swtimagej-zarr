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
package asdfswt;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.zip.InflaterInputStream;

import fitsswt.FitsSource;
import zarrswt.Parallel;

/**
 * The data of a binary block of an ASDF file, uncompressed: read directly from the file; lz4 (pieces
 * of e.g. 4 MB, decompressed independently when they are needed); zlib and bzip2 (one stream:
 * decompressed as a whole when first read).
 */
abstract class AsdfData {

	/** The length of the uncompressed data. */
	abstract long length();

	/** Reads segments of the same length (positions pos[i] in the uncompressed data) into out (segment i at i * len). */
	abstract void readSegments(long[] pos, int len, byte[] out) throws IOException;

	/** Frees the data that can be read again quickly. */
	void clearCache() {

	}

	/** Frees all data. */
	void close() {

		clearCache();
	}

	static AsdfData of(FitsSource src, AsdfFile.Block b) throws IOException {

		switch(b.compression) {
			case "":
				return new Raw(src, b);
			case "lz4":
				return new Lz4(src, b);
			case "zlib":
			case "bzp2":
				return new Whole(src, b);
			default:
				throw new IOException("The compression \"" + b.compression + "\" of the ASDF block is not supported (lz4, zlib, bzp2)");
		}
	}

	/* Uncompressed: the bytes of the file */
	private static final class Raw extends AsdfData {

		final FitsSource src;
		final AsdfFile.Block b;

		Raw(FitsSource src, AsdfFile.Block b) {

			this.src = src;
			this.b = b;
		}

		@Override
		long length() {

			return b.dataSize;
		}

		@Override
		void readSegments(long[] pos, int len, byte[] out) throws IOException {

			long[] p = new long[pos.length];
			for(int i = 0; i < p.length; i++)
				p[i] = pos[i] + b.start;
			src.readSegments(p, len, out);
		}
	}

	/* n bytes of a URL, with several requests at the same time */
	private static byte[] download(FitsSource src, long pos, int n) throws IOException {

		byte[] all = new byte[n];
		int part = 8 << 20;
		try {
			Parallel.run((int)(((long)n + part - 1) / part), i -> {
				int a = i * part, l = Math.min(part, n - a);
				System.arraycopy(src.read(pos + a, l), 0, all, a, l);
			});
		} catch(IOException | RuntimeException e) {
			throw e;
		} catch(Exception e) {
			throw new IOException(e);
		}
		return all;
	}

	/* Data in pieces of known sizes */
	private abstract static class Pieces extends AsdfData {

		/** The start of each piece in the uncompressed data, and the end. */
		long[] starts;

		@Override
		long length() {

			return starts[starts.length - 1];
		}

		int find(long pos) {

			int i = java.util.Arrays.binarySearch(starts, pos);
			return i >= 0 ? i : -i - 2;
		}

		abstract byte[] piece(int i) throws IOException;

		/** Called before the data are read. */
		void init() throws IOException {

		}

		/** Loads pieces that will be read, in parallel. */
		void prepare(int[] pieces) throws IOException {

		}

		@Override
		void readSegments(long[] pos, int len, byte[] out) throws IOException {

			init();
			java.util.TreeSet<Integer> need = new java.util.TreeSet<>();
			for(long p : pos) {
				if(p < 0 || p + len > length())
					throw new EOFException("The ASDF block is too short: " + (p + len) + " of " + length() + " bytes");
				for(int i = find(p); i < starts.length - 1 && starts[i] < p + len; i++)
					need.add(i);
			}
			/* A few pieces at a time: not all of a large array in memory */
			List<Integer> list = new ArrayList<>(need);
			int batch = Math.max(1, Runtime.getRuntime().availableProcessors());
			for(int s = 0; s < list.size(); s += batch) {
				int[] part = list.subList(s, Math.min(list.size(), s + batch)).stream().mapToInt(Integer::intValue).toArray();
				prepare(part);
				for(int i : part) {
					byte[] data = piece(i);
					for(int k = 0; k < pos.length; k++) {
						long a = Math.max(pos[k], starts[i]), e = Math.min(pos[k] + len, starts[i + 1]);
						if(a < e)
							System.arraycopy(data, (int)(a - starts[i]), out, k * len + (int)(a - pos[k]), (int)(e - a));
					}
				}
			}
		}
	}

	/*
	 * lz4 of the Python library asdf: pieces, each with its compressed length (4 bytes, big endian),
	 * its uncompressed length (4 bytes, little endian) and an lz4 block
	 */
	private static final class Lz4 extends Pieces {

		final FitsSource src;
		/* The position and the length of the lz4 block of a piece */
		private long[] at;
		private int[] len;
		private Object[] locks;
		/* An URL: all compressed bytes at once (the lengths of the pieces are within them) */
		private byte[] all;
		private final long allStart;
		private final AsdfFile.Block b;
		private final LinkedHashMap<Integer, byte[]> cache = new LinkedHashMap<>(64, 0.75f, true);
		private long cached;
		private final long maxCached;

		Lz4(FitsSource src, AsdfFile.Block b) throws IOException {

			this.src = src;
			this.b = b;
			allStart = b.start;
			maxCached = Math.min(512L << 20, Runtime.getRuntime().maxMemory() / 8);
		}

		@Override
		long length() {

			return b.dataSize;
		}

		/* Finds the pieces, when the data are first read (a URL: the download) */
		@Override
		synchronized void init() throws IOException {

			if(starts != null)
				return;
			if(src.isRemote() && all == null) {
				if(b.used > Integer.MAX_VALUE - 64)
					throw new IOException("The compressed ASDF block is too large to be read from a URL: download the file");
				all = download(src, b.start, (int)b.used);
			}
			List<long[]> p = new ArrayList<>();
			long pos = b.start, end = b.start + b.used, total = 0;
			while(pos < end) {
				if(pos + 8 > end)
					throw new EOFException("The lz4 data of the ASDF block are incomplete");
				byte[] h = read(pos, 8);
				long c = (h[0] & 255L) << 24 | (h[1] & 255) << 16 | (h[2] & 255) << 8 | h[3] & 255;
				long n = (h[7] & 255L) << 24 | (h[6] & 255) << 16 | (h[5] & 255) << 8 | h[4] & 255;
				if(c < 4 || pos + 4 + c > end || n > Integer.MAX_VALUE - 64)
					throw new IOException("The lz4 data of the ASDF block are damaged");
				p.add(new long[]{pos + 8, c - 4, total});
				total += n;
				pos += 4 + c;
			}
			at = new long[p.size()];
			len = new int[p.size()];
			locks = new Object[p.size()];
			long[] starts = new long[p.size() + 1];
			for(int i = 0; i < at.length; i++) {
				locks[i] = new Object();
				at[i] = p.get(i)[0];
				len[i] = (int)p.get(i)[1];
				starts[i] = p.get(i)[2];
			}
			starts[at.length] = total;
			if(total < b.dataSize)
				throw new IOException("The data of the ASDF block are incomplete: " + total + " of " + b.dataSize + " bytes");
			this.starts = starts;
		}

		private byte[] read(long pos, int n) throws IOException {

			return all != null ? java.util.Arrays.copyOfRange(all, (int)(pos - allStart), (int)(pos - allStart) + n) : src.read(pos, n);
		}

		@Override
		void prepare(int[] pieces) throws IOException {

			try {
				Parallel.run(pieces.length, i -> piece(pieces[i]));
			} catch(IOException | RuntimeException e) {
				throw e;
			} catch(Exception e) {
				throw new IOException(e);
			}
		}

		@Override
		byte[] piece(int i) throws IOException {

			byte[] d = cached(i);
			if(d != null)
				return d;
			/* Several tiles may need the piece at the same time: it is decompressed once */
			synchronized(locks[i]) {
				d = cached(i);
				return d != null ? d : load(i);
			}
		}

		private byte[] cached(int i) {

			synchronized(cache) {
				return cache.get(i);
			}
		}

		private byte[] load(int i) throws IOException {

			byte[] d = new byte[(int)(starts[i + 1] - starts[i])];
			lz4(read(at[i], len[i]), d);
			synchronized(cache) {
				if(cache.put(i, d) == null)
					cached += d.length;
				var it = cache.entrySet().iterator();
				while(cached > maxCached && it.hasNext()) {
					var e = it.next();
					if(e.getKey() == i)
						break;
					cached -= e.getValue().length;
					it.remove();
				}
			}
			return d;
		}

		@Override
		void clearCache() {

			synchronized(cache) {
				cache.clear();
				cached = 0;
			}
		}
	}

	/* zlib or bzip2: one stream */
	private static final class Whole extends Pieces {

		private static final int PIECE = 64 << 20;
		final FitsSource src;
		final AsdfFile.Block b;
		private byte[][] data;

		Whole(FitsSource src, AsdfFile.Block b) {

			this.src = src;
			this.b = b;
			int n = (int)((b.dataSize + PIECE - 1) / PIECE);
			starts = new long[n + 1];
			for(int i = 0; i <= n; i++)
				starts[i] = Math.min(b.dataSize, (long)i * PIECE);
		}

		@Override
		synchronized byte[] piece(int i) throws IOException {

			if(data == null) {
				Runtime rt = Runtime.getRuntime();
				if(b.dataSize > rt.maxMemory() - rt.totalMemory() + rt.freeMemory())
					throw new IOException("The " + b.compression + " compressed ASDF block (" + (b.dataSize >> 20)
							+ " MB uncompressed) is too large for the memory. Blocks without compression or with lz4 are read in parts.");
				byte[][] d = new byte[starts.length - 1][];
				try(InputStream in = open()) {
					for(int k = 0; k < d.length; k++) {
						d[k] = new byte[(int)(starts[k + 1] - starts[k])];
						if(in.readNBytes(d[k], 0, d[k].length) < d[k].length)
							throw new EOFException("The " + b.compression + " data of the ASDF block are incomplete");
					}
				}
				data = d;
			}
			return data[i];
		}

		private InputStream open() throws IOException {

			InputStream file = new InputStream() {

				private long at = b.start;
				private final long end = b.start + b.used;
				private InputStream part = new ByteArrayInputStream(new byte[0]);

				@Override
				public int read() throws IOException {

					byte[] one = new byte[1];
					return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
				}

				@Override
				public int read(byte[] o, int off, int len) throws IOException {

					if(len == 0)
						return 0;
					int n = part.read(o, off, len);
					if(n >= 0 || at >= end)
						return n;
					int l = (int)Math.min(4 << 20, end - at);
					part = new ByteArrayInputStream(src.read(at, l));
					at += l;
					return part.read(o, off, len);
				}
			};
			if(b.compression.equals("zlib"))
				return new InflaterInputStream(file, new java.util.zip.Inflater(), 1 << 16);
			try {
				return Bzip2.open(file);
			} catch(NoClassDefFoundError e) {
				throw new IOException("bzip2 needs Apache Commons Compress (commons-compress-*.jar in plugins/jars)");
			}
		}

		/* Not in clearCache(): the whole stream would have to be decompressed again for the next tile */
		@Override
		synchronized void close() {

			data = null;
		}
	}

	/* Loaded only for bzip2 (Commons Compress, a library of zarr-java) */
	private static final class Bzip2 {

		static InputStream open(InputStream in) throws IOException {

			return new org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(in, true);
		}
	}

	/** Decompresses an lz4 block (the raw block format) into out, which has the uncompressed length. */
	static void lz4(byte[] in, byte[] out) throws IOException {

		int i = 0, o = 0;
		try {
			while(i < in.length) {
				int token = in[i++] & 255, n = token >> 4;
				if(n == 15) {
					int b;
					do {
						b = in[i++] & 255;
						n += b;
					} while(b == 255);
				}
				System.arraycopy(in, i, out, o, n);
				i += n;
				o += n;
				if(i == in.length)
					break; // the last sequence has only literals
				int distance = in[i] & 255 | (in[i + 1] & 255) << 8;
				i += 2;
				int m = token & 15;
				if(m == 15) {
					int b;
					do {
						b = in[i++] & 255;
						m += b;
					} while(b == 255);
				}
				m += 4;
				int from = o - distance;
				if(distance == 0 || from < 0)
					throw new IOException("The lz4 data of the ASDF block are damaged");
				if(distance >= m)
					System.arraycopy(out, from, out, o, m);
				else
					for(int k = 0; k < m; k++)
						out[o + k] = out[from + k]; // overlapping: repeats
				o += m;
			}
		} catch(IndexOutOfBoundsException e) {
			throw new IOException("The lz4 data of the ASDF block are damaged");
		}
		if(o != out.length)
			throw new IOException("The lz4 data of the ASDF block are incomplete: " + o + " of " + out.length + " bytes");
	}
}
