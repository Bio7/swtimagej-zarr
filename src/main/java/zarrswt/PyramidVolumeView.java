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

import ij.ImagePlus;
import ij.gui.VolumeProvider;

/**
 * The pyramid view which is also an ij.gui.VolumeProvider: analyses of the volume (e.g. 3D
 * measurements) read the full resolution behind the displayed overview level in blocks. The methods
 * are those of PyramidView. Created by PyramidView.create only if the SWTImageJ has the interface.
 */
public class PyramidVolumeView extends PyramidView implements VolumeProvider {

	public PyramidVolumeView(TiledPyramid pyramid, int overview, ImagePlus imp) {

		super(pyramid, overview, imp);
	}
}
