package zarrswt;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** A least recently used cache of tiles, limited by the number of bytes of the pixels. */
final class TileCache {

	static final class Key {

		final int level, t, c, z, tileX, tileY;

		Key(int level, int t, int c, int z, int tileX, int tileY) {

			this.level = level;
			this.t = t;
			this.c = c;
			this.z = z;
			this.tileX = tileX;
			this.tileY = tileY;
		}

		@Override
		public boolean equals(Object o) {

			if(!(o instanceof Key))
				return false;
			Key k = (Key)o;
			return level == k.level && t == k.t && c == k.c && z == k.z && tileX == k.tileX && tileY == k.tileY;
		}

		@Override
		public int hashCode() {

			return Objects.hash(level, t, c, z, tileX, tileY);
		}
	}

	private final long maxBytes;
	private long bytes;
	private final Map<Key, ZarrImage.Tile> tiles = new LinkedHashMap<>(256, 0.75f, true);
	private final Map<Key, Long> sizes = new LinkedHashMap<>();

	TileCache(long maxBytes) {

		this.maxBytes = maxBytes;
	}

	synchronized ZarrImage.Tile get(Key key) {

		return tiles.get(key);
	}

	synchronized void put(Key key, ZarrImage.Tile tile, long size) {

		if(tiles.put(key, tile) == null) {
			sizes.put(key, size);
			bytes += size;
		}
		var it = tiles.entrySet().iterator();
		while(bytes > maxBytes && it.hasNext()) {
			Key oldest = it.next().getKey();
			if(oldest.equals(key))
				break;
			it.remove();
			Long s = sizes.remove(oldest);
			bytes -= s == null ? 0 : s;
		}
	}

	synchronized void clear() {

		tiles.clear();
		sizes.clear();
		bytes = 0;
	}
}
