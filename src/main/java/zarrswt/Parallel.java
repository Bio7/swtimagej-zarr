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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Decodes strips and tiles on all cores: one pool for all images, so that several readers at the
 * same time share the cores.
 * <p>
 * Not a ForkJoinPool: a thread of a ForkJoinPool (e.g. of a parallel stream that reads the tiles of a
 * region) that waits for a ForkJoinTask runs other tasks of its pool meanwhile; such a task may wait
 * for the strip that this thread is reading (a deadlock). Here the caller only waits.
 */
public final class Parallel {

	/** The work for an index. */
	public interface Task {

		void run(int i) throws Exception;
	}

	private static final class Worker extends Thread {

		Worker(Runnable r) {

			super(r, "Pyramid decoder");
			setDaemon(true);
		}
	}

	private static final ThreadPoolExecutor POOL;

	static {
		int cores = Runtime.getRuntime().availableProcessors();
		POOL = new ThreadPoolExecutor(cores, cores, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), Worker::new);
		POOL.allowCoreThreadTimeOut(true);
	}

	private Parallel() {

	}

	/** Runs the task for 0 - n-1 and waits; throws the exception of a failed one (those not started are skipped). */
	public static void run(int n, Task task) throws Exception {

		/* Called by a task: in this thread (waiting for a thread of the pool could block all of them) */
		if(n == 1 || Thread.currentThread() instanceof Worker) {
			for(int i = 0; i < n; i++)
				task.run(i);
			return;
		}
		AtomicReference<Throwable> error = new AtomicReference<>();
		CountDownLatch left = new CountDownLatch(n);
		for(int k = 0; k < n; k++) {
			int i = k;
			POOL.execute(() -> {
				try {
					if(error.get() == null)
						task.run(i);
				} catch(Throwable e) {
					error.compareAndSet(null, e);
				} finally {
					left.countDown();
				}
			});
		}
		try {
			left.await();
		} catch(InterruptedException e) {
			error.compareAndSet(null, e); // the tasks not started are skipped
			throw e;
		}
		Throwable e = error.get();
		if(e instanceof Error x)
			throw x;
		if(e != null)
			throw (Exception)e;
	}
}
