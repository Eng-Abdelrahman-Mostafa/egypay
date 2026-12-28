package io.github.engabdelrahmanmostafa.egypay.conformance;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/** Clears the fragments when a test session opens and writes the report when it closes. */
public final class ReportSessionListener implements LauncherSessionListener {
  @Override
  public void launcherSessionOpened(LauncherSession session) {
    if (System.getenv("EGYPAY_KEEP_FRAGMENTS") == null) {
      Report.clear();
    }
  }

  @Override
  public void launcherSessionClosed(LauncherSession session) {
    System.out.println("conformance report: " + Report.write());
  }
}
