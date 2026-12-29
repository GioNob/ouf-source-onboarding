package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Shared disposable JVM. The timeout includes both pipes and process termination. */
final class ReaderProcess {
  static final Semaphore SLOT=new Semaphore(1);
  interface Exchange<T> { T read(Process child) throws Exception; }

  static <T> T run(Class<?> worker,long timeoutMillis,Exchange<T> exchange,
                   Supplier<DomainFailure> stoppedError,Supplier<DomainFailure> timeoutError) {
    var args = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),
        "-Xmx320m","-XX:MaxDirectMemorySize=32m","-XX:MaxMetaspaceSize=96m","-XX:ActiveProcessorCount=2",
        "-XX:+ExitOnOutOfMemoryError","-XX:-UsePerfData","-XX:+DisableAttachMechanism","-Djava.awt.headless=true",
        "-Djava.security.manager=allow","-Djavax.xml.accessExternalDTD=","-Djavax.xml.accessExternalSchema=",
        "-cp",System.getProperty("java.class.path")));
    if (worker.getResource(worker.getSimpleName()+".class").toString().contains("BOOT-INF/")) {
      args.add("-Dloader.main="+worker.getName());
      args.add("org.springframework.boot.loader.launch.PropertiesLauncher");
    } else args.add(worker.getName());
    var builder = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
    builder.environment().clear();
    Process child = null;
    try {
      child = builder.start();
      Process process = child;
      var response = new FutureTask<>(() -> exchange.read(process));
      Thread.startVirtualThread(response);
      return response.get(timeoutMillis,TimeUnit.MILLISECONDS);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw stoppedError.get();
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof DomainFailure known) throw known;
      throw stoppedError.get();
    } catch (TimeoutException expired) {
      throw timeoutError.get();
    } catch (IOException stopped) {
      throw stoppedError.get();
    } finally {
      if (child != null && child.isAlive()) child.destroyForcibly();
    }
  }
}
