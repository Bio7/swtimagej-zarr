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

/**
 * A multi-resolution image of tiles (a Zarr/OME-Zarr image, a tiled TIFF): level 0 is
 * the full resolution, each further level smaller. One plane is addressed by t, c, z
 * (0 for a source with one plane). Used by the pyramid view (see PyramidView).
 */
public interface TiledPyramid extends AutoCloseable {

	int getLevelCount();

	int getWidth(int level);

	int getHeight(int level);

	int getTileWidth(int level);

	int getTileHeight(int level);

	/** 8, 16, 32 (float), 64 (double: the tiles have double[] pixels) or 24 (RGB: the tiles have int[] pixels). */
	int getBitDepth();

	/** The number of z planes of a level (pyramids reduced in z have fewer at the coarser levels). */
	default int getDepth(int level) {

		return 1;
	}

	/** The number of z planes stored together (a chunk along z, 1 for planes). */
	default int getTileDepth(int level) {
		return 1;
	}
	/**
	 * Level-0 pixels per pixel of a level along x and y, if exact (e.g. levels that take every
	 * 2^k-th pixel); null: the ratio of the widths and heights (the default).
	 */
	default double[] getDownsample(int level) {

		return null;
	}

	/** A tile from the cache, or null if it is not loaded (does not read). */
	Tile getCachedTile(int level, int t, int c, int z, int tileX, int tileY);

	/** Reads a tile (or takes it from the cache). Tiles at the right and bottom edges may be smaller or padded. */
	Tile readTile(int level, int t, int c, int z, int tileX, int tileY) throws Exception;

	/**
	 * True if reading a tile also loads the tiles beside it (images in strips: a strip is decoded in
	 * its whole width). The view then requests only one tile of each row.
	 */
	default boolean isReadInRows(int level) {

		return false;
	}

	/**
	 * The region shown now, in pixels of level 0 (a hint: images in strips keep the full resolution
	 * of this region when they decode it for a coarser level).
	 */
	default void setView(int x, int y, int w, int h) {

	}

	/** Frees the cached tiles (they are read again when needed). */
	void clearCache();

	@Override
	void close();
}
