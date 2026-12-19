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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import fitsswt.FitsSource;

/**
 * An ASDF file (Advanced Scientific Data Format, astronomy; e.g. of the Roman Space Telescope): a
 * tree of metadata (YAML) and binary blocks with the data of the arrays. Lists the arrays of the
 * tree that can be shown as images. The YAML is only parsed to nodes: no objects are created from
 * its tags.
 */
public final class AsdfFile implements AutoCloseable {

	/** A binary block. */
	static final class Block {

		/** "" (none), "zlib", "bzp2", "lz4", ... */
		String compression;
		/** The position of the data in the file, their length in the file and uncompressed. */
		long start, used, dataSize;
	}

	/** An array of the tree. */
	public static final class Array {

		/** The place in the tree, e.g. "roman/data". */
		public final String path;
		/** The ASDF type, e.g. "float32". */
		public final String type;
		/** The size along the axes (the last one: the columns). */
		public final long[] shape;
		/** The unit of the values, or null. */
		public final String unit;
		final boolean littleEndian;
		final long offset;
		/** The bytes from an element to the next one along each axis. */
		final long[] strides;
		final Block block;

		Array(String path, String type, long[] shape, String unit, boolean littleEndian, long offset, long[] strides, Block block) {

			this.path = path;
			this.type = type;
			this.shape = shape;
			this.unit = unit;
			this.littleEndian = littleEndian;
			this.offset = offset;
			this.strides = strides;
			this.block = block;
		}

		public int getWidth() {

			return (int)shape[shape.length - 1];
		}

		public int getHeight() {

			return (int)shape[shape.length - 2];
		}

		/** The planes: the product of the axes before the last two. */
		public long getPlanes() {

			long n = 1;
			for(int i = 0; i < shape.length - 2; i++)
				n *= shape[i];
			return n;
		}

		public String getCompression() {

			return block.compression;
		}

		@Override
		public String toString() {

			StringBuilder s = new StringBuilder(path + ": " + getWidth() + " x " + getHeight());
			if(shape.length > 2) {
				s.append(" x ");
				for(int i = shape.length - 3; i >= 0; i--)
					s.append(shape[i]).append(i > 0 ? " x " : "");
			}
			return s + ", " + type + (block.compression.isEmpty() ? "" : ", " + block.compression);
		}
	}

	private static final int MAX_TREE = 256 << 20;
	private final FitsSource source;
	private String tree = "";
	private Node root;
	private final List<Block> blocks = new ArrayList<>();
	private final List<Array> images = new ArrayList<>();
	/* Arrays that are not shown, with the reason */
	private final List<String> skipped = new ArrayList<>();

	private AsdfFile(FitsSource source) {

		this.source = source;
	}

	/** Opens an ASDF file (path or http(s) URL): reads the tree and the headers of the blocks. */
	public static AsdfFile open(String location) throws IOException {

		FitsSource src = FitsSource.open(location);
		try {
			AsdfFile f = new AsdfFile(src);
			f.readBlocks(f.readTree());
			f.findArrays(f.root, "", null, Collections.newSetFromMap(new IdentityHashMap<>()));
			return f;
		} catch(IOException | RuntimeException e) {
			src.close();
			throw e;
		}
	}

	/* Reads the tree (up to the line "..."); returns the position after it */
	private long readTree() throws IOException {

		ByteArrayOutputStream all = new ByteArrayOutputStream();
		byte[] b = new byte[0];
		long length = source.length();
		int from = 0, step = 1 << 16, end = -1;
		while(end < 0) {
			int n = (int)Math.min(step, length - all.size());
			if(n <= 0 || all.size() > MAX_TREE)
				throw new IOException("The tree of the ASDF file has no end");
			all.write(source.read(all.size(), n));
			b = all.toByteArray();
			if(from == 0) {
				if(b.length < 6 || !new String(b, 0, 5, StandardCharsets.US_ASCII).equals("#ASDF"))
					throw new IOException(new String(b, 0, Math.min(6, b.length), StandardCharsets.US_ASCII).equals("SIMPLE")
							? "This is a FITS file: use File > Import > Large FITS"
							: "Not an ASDF file (it does not start with #ASDF)");
				/* A file without a tree: blocks after the comment lines */
				int c = 0;
				while(c < b.length && b[c] == '#') {
					while(c < b.length && b[c] != '\n')
						c++;
					c++;
				}
				if(c + 4 <= b.length && isMagic(b, c))
					throw new IOException("The ASDF file has no tree (no names and types of the arrays)");
			}
			for(int i = from; i + 4 < b.length && end < 0; i++)
				if(b[i] == '\n' && b[i + 1] == '.' && b[i + 2] == '.' && b[i + 3] == '.' && (b[i + 4] == '\n' || b[i + 4] == '\r'))
					end = i + 1;
			/* The end of the file directly after "..." */
			if(end < 0 && b.length == length && b.length > 4 && b[b.length - 4] == '\n' && b[b.length - 3] == '.' && b[b.length - 2] == '.' && b[b.length - 1] == '.')
				end = b.length - 3;
			from = Math.max(1, b.length - 5);
			step = Math.min(16 << 20, step * 2);
		}
		tree = new String(b, 0, end, StandardCharsets.UTF_8);
		LoaderOptions o = new LoaderOptions();
		o.setCodePointLimit(Integer.MAX_VALUE);
		o.setMaxAliasesForCollections(Integer.MAX_VALUE);
		o.setNestingDepthLimit(500);
		try {
			root = new Yaml(o).compose(new StringReader(tree));
		} catch(RuntimeException e) {
			throw new IOException("The tree of the ASDF file can't be read: " + e.getMessage());
		}
		return end + 3;
	}

	private static boolean isMagic(byte[] b, int i) {

		return (b[i] & 255) == 0xd3 && b[i + 1] == 'B' && b[i + 2] == 'L' && b[i + 3] == 'K';
	}

	/* The headers of the blocks: the first after the tree (with padding), each directly after the last one */
	private void readBlocks(long pos) throws IOException {

		long length = source.length();
		/* The first one */
		boolean found = false;
		while(!found && pos + 4 <= length) {
			int n = (int)Math.min(1 << 16, length - pos);
			byte[] b = source.read(pos, n);
			int i = 0;
			while(i + 4 <= n && !isMagic(b, i))
				i++;
			found = i + 4 <= n;
			pos += found ? i : Math.max(1, n - 3);
		}
		if(!found)
			return;
		while(pos + 54 <= length) {
			byte[] b = source.read(pos, 54);
			if(!isMagic(b, 0))
				break; // the index of the blocks
			ByteBuffer h = ByteBuffer.wrap(b); // big endian
			int headerSize = h.getShort(4) & 0xffff;
			boolean streamed = (h.getInt(6) & 1) != 0;
			Block k = new Block();
			k.compression = new String(b, 10, 4, StandardCharsets.US_ASCII).replace("\0", "").trim();
			long allocated = h.getLong(14);
			k.start = pos + 6 + headerSize;
			k.used = streamed ? length - k.start : h.getLong(22);
			k.dataSize = streamed || k.compression.isEmpty() ? k.used : h.getLong(30);
			if(headerSize < 48 || k.used < 0 || allocated < 0 || k.dataSize < 0)
				throw new IOException("Block " + blocks.size() + " of the ASDF file is damaged");
			if(k.start + k.used > length)
				throw new IOException("The ASDF file is incomplete: block " + blocks.size() + " ends at " + (k.start + k.used) + ", the file at " + length);
			blocks.add(k);
			if(streamed)
				break;
			pos = k.start + allocated;
		}
	}

	private static Node get(Node map, String key) {

		if(map instanceof MappingNode m)
			for(NodeTuple t : m.getValue())
				if(t.getKeyNode() instanceof ScalarNode k && k.getValue().equals(key))
					return t.getValueNode();
		return null;
	}

	private static String text(Node n) {

		return n instanceof ScalarNode s ? s.getValue() : null;
	}

	/* The arrays of the tree, in their order */
	private void findArrays(Node n, String path, String unit, Set<Node> visited) {

		if(n == null || n instanceof ScalarNode || !visited.add(n))
			return;
		String tag = n.getTag().getValue();
		if(tag.contains("core/ndarray")) {
			try {
				Array a = array(n, path, unit);
				if(a != null)
					images.add(a);
			} catch(IOException | RuntimeException e) {
				skipped.add(path + ": " + e.getMessage());
			}
			return;
		}
		if(n instanceof MappingNode m) {
			/* A quantity: {value: array, unit: ...} */
			boolean quantity = tag.contains("unit/quantity");
			String u = quantity ? text(get(n, "unit")) : unit;
			for(NodeTuple t : m.getValue()) {
				String key = text(t.getKeyNode());
				findArrays(t.getValueNode(), quantity && "value".equals(key) ? path : path.isEmpty() ? String.valueOf(key) : path + "/" + key, u, visited);
			}
		} else if(n instanceof SequenceNode s) {
			int i = 0;
			for(Node c : s.getValue())
				findArrays(c, path + "/" + i++, unit, visited);
		}
	}

	/** The bytes of an element (0: not an image type). */
	static int bytes(String type) {

		switch(type) {
			case "int8":
			case "uint8":
			case "bool8":
				return 1;
			case "int16":
			case "uint16":
			case "float16":
				return 2;
			case "int32":
			case "uint32":
			case "float32":
				return 4;
			case "int64":
			case "uint64":
			case "float64":
				return 8;
			default:
				return 0;
		}
	}

	private Array array(Node n, String path, String unit) throws IOException {

		Node shapeNode = get(n, "shape"), source = get(n, "source");
		if(!(shapeNode instanceof SequenceNode sn) || source == null)
			return null; // a short array in the tree
		int dims = sn.getValue().size();
		String type = text(get(n, "datatype"));
		if(dims < 2)
			return null; // not an image
		if(type == null || bytes(type) == 0)
			throw new IOException(type == null ? "a table" : "the type " + type + " is not supported");
		int size = bytes(type);
		int index;
		try {
			index = Integer.parseInt(text(source));
		} catch(NumberFormatException e) {
			throw new IOException("the data are in another file (" + text(source) + ")");
		}
		if(index < 0)
			index += blocks.size();
		if(index < 0 || index >= blocks.size())
			throw new IOException("there is no block " + text(source));
		Block b = blocks.get(index);
		String o = text(get(n, "offset"));
		long offset = o == null ? 0 : Long.parseLong(o);
		long[] shape = new long[dims];
		for(int i = 0; i < dims; i++) {
			String s = text(sn.getValue().get(i));
			shape[i] = "*".equals(s) ? -1 : Long.parseLong(s);
		}
		if(shape[0] < 0) {
			/* A streamed array: as many rows as there are data */
			long row = size;
			for(int i = 1; i < dims; i++)
				row *= shape[i];
			shape[0] = row <= 0 ? 0 : (b.dataSize - offset) / row;
		}
		long[] strides = new long[dims];
		if(get(n, "strides") instanceof SequenceNode st && st.getValue().size() == dims)
			for(int i = 0; i < dims; i++)
				strides[i] = Long.parseLong(text(st.getValue().get(i)));
		else {
			long k = size;
			for(int i = dims - 1; i >= 0; i--) {
				strides[i] = k;
				k *= shape[i];
			}
		}
		/* Arrays of columns, e.g. (rows, columns, 1): the last axis is dropped */
		while(dims > 2 && shape[dims - 1] == 1) {
			dims--;
			shape = java.util.Arrays.copyOf(shape, dims);
			strides = java.util.Arrays.copyOf(strides, dims);
		}
		long first = offset, last = offset + size;
		for(int i = 0; i < dims; i++) {
			if(shape[i] <= 0)
				return null; // empty
			if(shape[i] > 1 << 30)
				throw new IOException("too large");
			long d = (shape[i] - 1) * strides[i];
			first += Math.min(0, d);
			last += Math.max(0, d);
		}
		if(first < 0 || last > b.dataSize)
			throw new IOException("the block is too short (" + b.dataSize + " of " + last + " bytes)");
		if(shape[dims - 1] < 2 || shape[dims - 2] < 2)
			return null; // a row or a column
		return new Array(path, type, shape, unit, !"big".equals(text(get(n, "byteorder"))), offset, strides, b);
	}

	/** The arrays with at least two axes, in the order of the tree. */
	public List<Array> getImages() {

		return Collections.unmodifiableList(images);
	}

	/** The arrays that can't be shown, with the reason. */
	public List<String> getSkipped() {

		return Collections.unmodifiableList(skipped);
	}

	/**
	 * An array by its path, its index or "auto" (the first one named "data", else the first one of the
	 * largest); null if there is none.
	 */
	public Array getImage(String name) {

		for(Array a : images)
			if(a.path.equals(name))
				return a;
		if(name != null && name.matches("\\d+") && Integer.parseInt(name) < images.size())
			return images.get(Integer.parseInt(name));
		if(name != null && !name.isEmpty() && !name.equals("auto"))
			return null;
		for(Array a : images)
			if(a.path.equals("data") || a.path.endsWith("/data"))
				return a;
		Array best = null;
		for(Array a : images)
			if(best == null || (long)a.getWidth() * a.getHeight() * a.getPlanes() > (long)best.getWidth() * best.getHeight() * best.getPlanes())
				best = a;
		return best;
	}

	/** A value of the tree, e.g. get("roman/meta/telescope"), or null. */
	public String getValue(String path) {

		Node n = root;
		for(String k : path.split("/"))
			n = get(n, k);
		return text(n);
	}

	/** The pixel size in arcsec, if the file gives it (Roman mosaics: meta/wcsinfo/pixel_scale), else null. */
	public Double getPixelScaleArcsec() {

		String v = getValue("roman/meta/wcsinfo/pixel_scale");
		try {
			double s = v == null ? 0 : Double.parseDouble(v);
			/* In degrees or arcsec (depends on the version of the schema): the pixels of Roman are 0.11 arcsec or smaller */
			return s <= 0 || s > 60 ? null : s < 0.005 ? s * 3600 : s;
		} catch(NumberFormatException e) {
			return null;
		}
	}

	/** The tree (YAML). */
	public String getTree() {

		return tree;
	}

	public FitsSource getSource() {

		return source;
	}

	@Override
	public void close() {

		source.close();
	}

	@Override
	public String toString() {

		return String.format(Locale.ROOT, "%s: %d blocks, %d images", source.getName(), blocks.size(), images.size());
	}
}
