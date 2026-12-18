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

/** A tile of a pyramid level: its position and size in the level and its pixels (row stride: width). */
public final class Tile {

	public final int x, y, width, height;
	/** byte[], short[], float[], double[] (64-bit) or int[] (RGB) */
	public final Object pixels;

	public Tile(int x, int y, int width, int height, Object pixels) {

		this.x = x;
		this.y = y;
		this.width = width;
		this.height = height;
		this.pixels = pixels;
	}
}
