package dev.davidv.translator.privacy;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Test-only Java provider runs in the test package without the target's Kotlin runtime. */
public final class StalledDocumentProvider extends ContentProvider {
  private final java.util.concurrent.Semaphore writers = new java.util.concurrent.Semaphore(3);
  @Override public boolean onCreate() { return true; }
  @Override public String getType(Uri uri) { return "application/octet-stream"; }
  @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { return null; }
  @Override public Uri insert(Uri uri, ContentValues values) { return null; }
  @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
  @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
  @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws java.io.FileNotFoundException {
    int caller = android.os.Binder.getCallingUid();
    String testPackage = getContext().getPackageName();
    String testSuffix = ".test";
    if (!testPackage.endsWith(testSuffix)) throw new SecurityException();
    String targetPackage = testPackage.substring(0, testPackage.length() - testSuffix.length());
    final int target;
    try { target = getContext().getPackageManager().getApplicationInfo(targetPackage, 0).uid; }
    catch (android.content.pm.PackageManager.NameNotFoundException error) { throw new SecurityException(); }
    if (caller != android.os.Process.myUid() && caller != target) throw new SecurityException();
    String role = uri.getLastPathSegment();
    if (!("file".equals(role) || "model".equals(role) || "shortlist".equals(role) || "vocabulary".equals(role)))
      throw new java.io.FileNotFoundException();
    if (!writers.tryAcquire()) throw new java.io.FileNotFoundException();
    final ParcelFileDescriptor[] pipe;
    try { pipe = ParcelFileDescriptor.createPipe(); }
    catch (IOException error) { writers.release(); throw new java.io.FileNotFoundException(); }
    Thread worker = new Thread(() -> {
      try {
        if ("file".equals(uri.getLastPathSegment())) {
          Thread.sleep(15000);
        } else {
          try (InputStream input = getContext().getAssets().open("setup-wire/" + uri.getLastPathSegment() + ".wire");
               OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
            byte[] bytes = new byte[65536];
            for (int count; (count = input.read(bytes)) != -1; ) output.write(bytes, 0, count);
          }
        }
      } catch (IOException | InterruptedException ignored) {
        // Closing the pipe is the fixture's error indication.
      } finally {
        try { pipe[1].close(); } catch (IOException ignored) { }
        writers.release();
      }
    }, "test-document");
    try { worker.start(); }
    catch (RuntimeException error) {
      try { pipe[0].close(); } catch (IOException ignored) { }
      try { pipe[1].close(); } catch (IOException ignored) { }
      writers.release();
      throw error;
    }
    return pipe[0];
  }
}
