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
package fitsswt;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The bytes of a FITS or TIFF file: a local file or an http(s) URL (HTTP range requests; several
 * ranges in one request if the server supports multipart/byteranges).
 */
public abstract class FitsSource implements AutoCloseable {

	/** The length of the file in bytes. */
	public abstract long length();

	/** Reads segments of the same length (positions pos[i]) into out (segment i at i * len). */
	public abstract void readSegments(long[] pos, int len, byte[] out) throws IOException;

	public byte[] read(long pos, int len) throws IOException {

		byte[] b = new byte[len];
		readSegments(new long[]{pos}, len, b);
		return b;
	}

	/** A short name (the file name). */
	public abstract String getName();

	/** The path or URL. */
	public abstract String getLocation();

	public boolean isRemote() {

		return false;
	}

	@Override
	public abstract void close();

	public static FitsSource open(String location) throws IOException {

		String l = location.trim();
		String lower = l.toLowerCase(java.util.Locale.ROOT);
		if(lower.startsWith("http://") || lower.startsWith("https://"))
			return new Http(l);
		return new Local(Path.of(l));
	}

	/* A local file */
	static final class Local extends FitsSource {

		private final Path path;
		private final FileChannel ch;
		private final long length;

		Local(Path path) throws IOException {

			this.path = path;
			this.ch = FileChannel.open(path, StandardOpenOption.READ);
			this.length = ch.size();
		}

		@Override
		public long length() {

			return length;
		}

		@Override
		public void readSegments(long[] pos, int len, byte[] out) throws IOException {

			for(int i = 0; i < pos.length; i++) {
				ByteBuffer b = ByteBuffer.wrap(out, i * len, len);
				long p = pos[i];
				while(b.hasRemaining()) {
					int n = ch.read(b, p);
					if(n < 0)
						throw new IOException("End of file at " + p);
					p += n;
				}
			}
		}

		@Override
		public String getName() {

			return path.getFileName().toString();
		}

		@Override
		public String getLocation() {

			return path.toString();
		}

		@Override
		public void close() {

			try {
				ch.close();
			} catch(IOException e) {
			}
		}
	}

	/* An http(s) URL: range requests, up to MAX_RANGES segments per request, requests in parallel */
	static final class Http extends FitsSource {

		private static final int MAX_RANGES = 64, THREADS = 8;
		private final URI uri;
		private final HttpClient client;
		private final long length;
		private final ExecutorService pool = Executors.newFixedThreadPool(THREADS, r -> {
			Thread t = new Thread(r, "SWTImageJ http");
			t.setDaemon(true);
			return t;
		});
		private volatile boolean multipart = true;

		Http(String url) throws IOException {

			this.uri = URI.create(url);
			this.client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build();
			try {
				HttpResponse<Void> r = client.send(request().method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
				if(r.statusCode() >= 400)
					throw new IOException("HTTP " + r.statusCode() + " for " + url);
				length = r.headers().firstValueAsLong("Content-Length").orElse(-1);
				if(!r.headers().firstValue("Accept-Ranges").orElse("").contains("bytes"))
					throw new IOException("The server does not support range requests: " + url);
			} catch(InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException(e);
			}
		}

		private HttpRequest.Builder request() {

			return HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).header("User-Agent", "SWTImageJ");
		}

		@Override
		public long length() {

			return length;
		}

		@Override
		public boolean isRemote() {

			return true;
		}

		@Override
		public void readSegments(long[] pos, int len, byte[] out) throws IOException {

			List<Future<?>> parts = new ArrayList<>();
			for(int start = 0; start < pos.length; start += MAX_RANGES) {
				int s = start, e = Math.min(pos.length, start + MAX_RANGES);
				parts.add(pool.submit(() -> {
					readGroup(pos, s, e, len, out);
					return null;
				}));
			}
			try {
				for(Future<?> f : parts)
					f.get();
			} catch(InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException(e);
			} catch(java.util.concurrent.ExecutionException e) {
				throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
			}
		}

		/* Segments s..e-1: one multipart request, or one request per segment */
		private void readGroup(long[] pos, int s, int e, int len, byte[] out) throws IOException, InterruptedException {

			if(e - s == 1 || !multipart) {
				for(int i = s; i < e; i++)
					single(pos[i], len, out, i * len);
				return;
			}
			StringBuilder range = new StringBuilder("bytes=");
			for(int i = s; i < e; i++)
				range.append(i > s ? "," : "").append(pos[i]).append('-').append(pos[i] + len - 1);
			HttpResponse<byte[]> r = client.send(request().header("Range", range.toString()).build(), HttpResponse.BodyHandlers.ofByteArray());
			String type = r.headers().firstValue("Content-Type").orElse("");
			if(r.statusCode() != 206 || !type.startsWith("multipart/byteranges")) {
				/* No multipart: one range per request from now on */
				multipart = false;
				for(int i = s; i < e; i++)
					single(pos[i], len, out, i * len);
				return;
			}
			int b = type.indexOf("boundary=");
			String boundary = type.substring(b + 9).replace("\"", "").trim();
			parseMultipart(r.body(), boundary, pos, s, e, len, out);
		}

		private void single(long p, int len, byte[] out, int off) throws IOException, InterruptedException {

			HttpResponse<byte[]> r = client.send(request().header("Range", "bytes=" + p + "-" + (p + len - 1)).build(), HttpResponse.BodyHandlers.ofByteArray());
			byte[] body = r.body();
			if(r.statusCode() != 206 || body.length < len)
				throw new IOException("HTTP " + r.statusCode() + ", " + body.length + " of " + len + " bytes at " + p);
			System.arraycopy(body, 0, out, off, len);
		}

		/* The parts of a multipart/byteranges body: each has a Content-Range header */
		private static void parseMultipart(byte[] body, String boundary, long[] pos, int s, int e, int len, byte[] out) throws IOException {

			byte[] marker = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
			int at = 0, found = 0;
			while(true) {
				at = indexOf(body, marker, at);
				if(at < 0)
					break;
				at += marker.length;
				if(at + 1 < body.length && body[at] == '-' && body[at + 1] == '-')
					break; // the end
				int headersEnd = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), at);
				if(headersEnd < 0)
					break;
				String headers = new String(body, at, headersEnd - at, StandardCharsets.ISO_8859_1);
				int cr = headers.toLowerCase(java.util.Locale.ROOT).indexOf("content-range:");
				if(cr < 0)
					throw new IOException("A part without Content-Range");
				String v = headers.substring(cr + 14).trim();
				v = v.substring(v.indexOf("bytes") + 5).trim();
				long first = Long.parseLong(v.substring(0, v.indexOf('-')).trim());
				int data = headersEnd + 4;
				/* The segments that start in this part (the server may merge neighbouring ranges) */
				long last = Long.parseLong(v.substring(v.indexOf('-') + 1, v.indexOf('/')).trim());
				for(int i = s; i < e; i++)
					if(pos[i] >= first && pos[i] + len - 1 <= last) {
						System.arraycopy(body, data + (int)(pos[i] - first), out, i * len, len);
						found++;
					}
				at = data + (int)(last - first + 1);
			}
			if(found < e - s)
				throw new IOException("Multipart response: " + found + " of " + (e - s) + " ranges");
		}

		private static int indexOf(byte[] a, byte[] m, int from) {

			outer: for(int i = Math.max(0, from); i <= a.length - m.length; i++) {
				for(int k = 0; k < m.length; k++)
					if(a[i + k] != m[k])
						continue outer;
				return i;
			}
			return -1;
		}

		@Override
		public String getName() {

			String p = uri.getPath();
			return p.substring(p.lastIndexOf('/') + 1);
		}

		@Override
		public String getLocation() {

			return uri.toString();
		}

		@Override
		public void close() {

			pool.shutdownNow();
		}
	}
}
