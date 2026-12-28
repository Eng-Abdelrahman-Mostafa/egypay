package io.github.engabdelrahmanmostafa.egypay.conformance;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The conformance report. Each test JVM records what it proved into a fragment under {@code
 * target/conformance/}; when the JUnit session closes the fragments are merged into the report
 * ({@code EGYPAY_REPORT}, default {@code java/conformance-report.json}).
 */
public final class Report {
  private Report() {}

  public static final Path FRAGMENTS =
      System.getenv("EGYPAY_FRAGMENTS") != null
          ? Path.of(System.getenv("EGYPAY_FRAGMENTS"))
          : Vectors.REPO
              .resolve("java")
              .resolve("egypay-core")
              .resolve("target")
              .resolve("conformance");

  private static final TreeSet<String> PASSED = new TreeSet<>();
  private static final TreeSet<String> SCENARIOS = new TreeSet<>();
  private static final List<Json> FAILED = new ArrayList<>();
  private static TreeSet<String> operations;
  private static final String FRAGMENT = "fragment-" + ProcessHandle.current().pid() + ".json";

  public static synchronized void pass(String id) {
    PASSED.add(id);
    flush();
  }

  public static synchronized void fail(String id, String message) {
    FAILED.add(Json.obj("id", id, "message", message));
    flush();
  }

  public static synchronized void scenarios(Collection<String> ids) {
    SCENARIOS.addAll(ids);
    flush();
  }

  public static synchronized void operations(Collection<String> ops) {
    operations = new TreeSet<>(ops);
    flush();
  }

  /** Clear old fragments (session start). */
  public static void clear() {
    if (!Files.isDirectory(FRAGMENTS)) {
      return;
    }
    try (Stream<Path> files = Files.list(FRAGMENTS)) {
      for (Path f : files.toList()) {
        Files.deleteIfExists(f);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void flush() {
    Json.Obj frag = Json.obj("passed", PASSED, "scenarios_passed", SCENARIOS, "failed", FAILED);
    if (operations != null) {
      frag.put("operations", operations);
    }
    try {
      Files.createDirectories(FRAGMENTS);
      Files.writeString(FRAGMENTS.resolve(FRAGMENT), JsonCodec.encode(frag));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Merge the fragments into the report; returns its path. */
  public static Path write() {
    String env = System.getenv("EGYPAY_REPORT");
    Path path =
        env != null && !env.isBlank()
            ? Path.of(env)
            : Vectors.REPO.resolve("java").resolve("conformance-report.json");
    TreeSet<String> passed = new TreeSet<>();
    TreeSet<String> scenarios = new TreeSet<>();
    List<Json> failed = new ArrayList<>();
    Json ops = null;
    if (Files.isDirectory(FRAGMENTS)) {
      try (Stream<Path> files = Files.list(FRAGMENTS)) {
        for (Path f : files.sorted().toList()) {
          if (!f.getFileName().toString().endsWith(".json")) {
            continue;
          }
          Json.Obj frag = (Json.Obj) JsonCodec.decode(Files.readAllBytes(f));
          frag.array("passed").forEach(j -> passed.add(j.asString()));
          frag.array("scenarios_passed").forEach(j -> scenarios.add(j.asString()));
          frag.array("failed").forEach(failed::add);
          if (frag.has("operations")) {
            ops = frag.get("operations");
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    Json.Obj report =
        Json.obj(
            "impl",
            "java",
            "impl_version",
            Egypay.VERSION,
            "spec",
            specVersion(),
            "passed",
            passed,
            "failed",
            failed,
            "scenarios_passed",
            scenarios);
    if (ops != null) {
      report.put("operations", ops);
    }
    try {
      if (path.getParent() != null) {
        Files.createDirectories(path.getParent());
      }
      Files.writeString(path, JsonCodec.encode(report) + "\n", StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return path;
  }

  public static String specVersion() {
    try {
      return Files.readString(Vectors.SPEC.resolve("SPEC_VERSION")).trim();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
