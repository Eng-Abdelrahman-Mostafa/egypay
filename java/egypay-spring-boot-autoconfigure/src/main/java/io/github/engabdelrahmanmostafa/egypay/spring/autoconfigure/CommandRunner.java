package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;

/**
 * Runs one of egypay's console commands when the application starts with {@code
 * --egypay.command=<name>} (its flags in {@code --egypay.args="--limit 50"} or as the remaining
 * plain arguments), prints what it writes and, unless {@code egypay.command-exit=false}, exits with
 * its code:
 *
 * <pre>java -jar app.jar --egypay.command=egypay:reconcile --egypay.args="--older-than 30"</pre>
 */
public final class CommandRunner implements ApplicationRunner {
  private final Egypay egypay;
  private final EgypayProperties properties;
  private final ApplicationContext context;
  private final PrintStream out;
  private volatile Integer exitCode;

  public CommandRunner(
      Egypay egypay, EgypayProperties properties, ApplicationContext context, PrintStream out) {
    this.egypay = egypay;
    this.properties = properties;
    this.context = context;
    this.out = out;
  }

  /** The exit code of the command that ran (null when none ran). */
  public Integer exitCode() {
    return exitCode;
  }

  @Override
  public void run(ApplicationArguments arguments) {
    String name = properties.getCommand();
    if (name == null || name.isBlank()) {
      return;
    }
    List<String> args = new ArrayList<>();
    String line = properties.getArgs();
    if (line != null) {
      for (String a : line.trim().split("\\s+")) {
        if (!a.isEmpty()) {
          args.add(a);
        }
      }
    }
    args.addAll(arguments.getNonOptionArgs());
    int code;
    try {
      code = egypay.commands().run(name.trim(), args, out);
    } catch (RuntimeException e) {
      out.println("error: " + e.getMessage());
      code = 1;
    }
    out.flush();
    exitCode = code;
    if (properties.isCommandExit()) {
      int status = code;
      System.exit(SpringApplication.exit(context, () -> status));
    }
  }
}
