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

import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.ProgressBar;
import org.eclipse.swt.widgets.Shell;

import ij.IJ;
import ij.macro.Interpreter;

/**
 * Runs a task that reads a file or URL and shows a window with the megabytes read, the speed and a
 * Cancel button if it takes longer than half a second; the status bar shows the same. The task runs in
 * its own thread, so that the window also works if the caller is the user interface thread.
 */
public final class ReadProgress {

	private static final int DELAY = 500, INTERVAL = 200;
	private final String title, text;
	private final long expected;
	private final LongSupplier read;
	private final Runnable cancel;
	private final long start = System.currentTimeMillis();
	/* Of the user interface thread */
	private Shell shell;
	private ProgressBar bar;
	private Label label;
	private volatile boolean cancelled, finished;

	private ReadProgress(String title, String text, long expected, LongSupplier read, Runnable cancel) {

		this.title = title;
		this.text = text;
		this.expected = expected;
		this.read = read;
		this.cancel = cancel;
	}

	/**
	 * Runs the task. Cancel closes the source, which ends its running requests.
	 *
	 * @param expected
	 *            the bytes that will be read, or 0 if unknown
	 * @throws CancellationException
	 *             if it was cancelled in the window
	 */
	public static <T> T run(String title, String text, FitsSource src, long expected, Callable<T> task) throws Exception {

		long before = src.getBytesRead();
		return run(title, text, expected, () -> src.getBytesRead() - before, src::close, task);
	}

	/** As above, for a task without a source yet (Cancel doesn't wait for its end). */
	public static <T> T run(String title, String text, Callable<T> task) throws Exception {

		return run(title, text, 0, () -> 0, () -> {
		}, task);
	}

	private static <T> T run(String title, String text, long expected, LongSupplier read, Runnable cancel, Callable<T> task) throws Exception {

		IJ.showStatus(text);
		if(IJ.getInstance() == null || Interpreter.isBatchMode())
			return task.call();
		return new ReadProgress(title, text, expected, read, cancel).run(task);
	}

	private <T> T run(Callable<T> task) throws Exception {

		FutureTask<T> future = new FutureTask<>(task);
		Thread t = new Thread(future, "SWTImageJ read");
		t.setDaemon(true);
		t.start();
		Display display = Display.getDefault();
		boolean ui = display.getThread() == Thread.currentThread();
		try {
			long next = start + DELAY;
			while(!future.isDone() && !cancelled) {
				long now = System.currentTimeMillis();
				if(now >= next) {
					next = now + INTERVAL;
					if(ui)
						update(display);
					else if(!display.isDisposed())
						display.asyncExec(() -> update(display));
				}
				if(ui) {
					if(!display.readAndDispatch())
						Thread.sleep(10);
				} else
					try {
						future.get(50, TimeUnit.MILLISECONDS);
					} catch(TimeoutException | ExecutionException e) {
						// not finished, or the error is thrown below
					}
			}
			if(cancelled) {
				cancel.run();
				Thread closer = new Thread(() -> closeResult(future), "SWTImageJ read cancelled");
				closer.setDaemon(true);
				closer.start();
				throw new CancellationException("Cancelled");
			}
			return future.get();
		} catch(ExecutionException e) {
			if(e.getCause() instanceof Exception x)
				throw x;
			if(e.getCause() instanceof Error x)
				throw x;
			throw e;
		} finally {
			finished = true;
			if(!display.isDisposed())
				display.asyncExec(() -> {
					if(shell != null && !shell.isDisposed())
						shell.dispose();
				});
			IJ.showProgress(1.0);
			if(cancelled)
				IJ.showStatus(title + ": cancelled");
		}
	}

	/* A file that is opened after Cancel is closed again */
	private static void closeResult(FutureTask<?> future) {

		try {
			if(future.get() instanceof AutoCloseable c)
				c.close();
		} catch(Exception e) {
			// the task failed because of Cancel
		}
	}

	/* Opens the window or updates it */
	private void update(Display display) {

		if(finished || cancelled || display.isDisposed())
			return;
		if(shell == null) {
			Shell parent = display.getActiveShell();
			shell = parent != null ? new Shell(parent, SWT.DIALOG_TRIM) : new Shell(display, SWT.DIALOG_TRIM);
			shell.setText(title);
			GridLayout layout = new GridLayout(1, false);
			layout.marginWidth = layout.marginHeight = 12;
			layout.verticalSpacing = 8;
			shell.setLayout(layout);
			Label what = new Label(shell, SWT.WRAP);
			what.setText(text.replace("&", "&&"));
			GridData wide = new GridData(SWT.FILL, SWT.CENTER, true, false);
			wide.widthHint = 420;
			what.setLayoutData(wide);
			bar = new ProgressBar(shell, expected > 0 ? SWT.SMOOTH : SWT.INDETERMINATE);
			if(expected > 0)
				bar.setMaximum(1000);
			bar.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
			label = new Label(shell, SWT.NONE);
			label.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
			Button b = new Button(shell, SWT.PUSH);
			b.setText("Cancel");
			b.setLayoutData(new GridData(SWT.END, SWT.CENTER, false, false));
			b.addListener(SWT.Selection, e -> shell.close());
			/* Also Esc and the close button of the window */
			shell.addListener(SWT.Close, e -> cancelled = true);
			shell.pack();
			if(parent != null) {
				org.eclipse.swt.graphics.Rectangle r = parent.getBounds();
				shell.setLocation(r.x + (r.width - shell.getSize().x) / 2, r.y + (r.height - shell.getSize().y) / 3);
			}
			shell.open();
		}
		if(shell.isDisposed())
			return;
		long n = Math.max(0, read.getAsLong());
		String s = describe(n, expected, System.currentTimeMillis() - start);
		label.setText(s);
		if(expected > 0) {
			double f = Math.min(0.999, (double)n / expected);
			bar.setSelection((int)(f * 1000));
			IJ.showProgress(f);
		}
		IJ.showStatus(s.isEmpty() ? text : text + ": " + s);
	}

	/** E.g. "35 of 168 MB (12.3 MB/s)". */
	static String describe(long n, long expected, long ms) {

		if(n <= 0)
			return "";
		String s = expected > 0 ? String.format(Locale.ROOT, "%.0f of %.0f MB", Math.min(n, expected) / 1e6, expected / 1e6) : String.format(Locale.ROOT, "%.1f MB", n / 1e6);
		return s + String.format(Locale.ROOT, " (%.1f MB/s)", n / 1e3 / Math.max(1, ms));
	}
}
