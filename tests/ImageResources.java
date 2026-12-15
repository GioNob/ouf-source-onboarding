import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;

/** Run against /app/application.jar copied from the final image. */
class ImageResources {
  public static void main(String[] args) throws Exception {
    var resources = Path.of("src/main/resources");
    var inputs = new LinkedHashMap<Path,String>();
    try (var files = Files.walk(resources)) {
      files.filter(Files::isRegularFile).forEach(file ->
          inputs.put(file, resources.relativize(file).toString().replace('\\','/')));
    }
    for (String schema : List.of("contract-next-step-v1.json", "ouf.row-model.v1/ouf.row-model.v1.schema.json",
        "ouf.row-model.v2/ouf.row-model.v2.schema.json", "ouf.row-model.v2/ouf.mapping-bundle.v1.schema.json",
        "ouf.row-model.v2/ouf.lot-outcome.v1.schema.json")) {
      var file = Path.of("contracts",schema);
      inputs.put(file,"contracts/"+file.getFileName());
    }
    try (var files = Files.newDirectoryStream(Path.of("catalogue"),"*-capabilities.json")) {
      for (var file : files) inputs.put(file,"catalogue/"+file.getFileName());
    }

    // CI supplies onboarding-jar directly, bypassing the Dockerfile's Maven stage.
    var copies = Files.readAllLines(Path.of("Dockerfile")).stream()
        .takeWhile(line -> !line.startsWith("RUN timeout") && !line.startsWith("FROM scratch"))
        .filter(line -> line.startsWith("COPY ")).map(line -> line.split(" +")).toList();
    try (var jar = new ZipFile(args[0])) {
      for (var input : inputs.entrySet()) {
        var file = input.getKey();
        boolean staged = copies.stream().anyMatch(copy -> {
          if (copy[1].equals(copy[2])) return file.startsWith(copy[2]);
          int slash = copy[1].lastIndexOf('/');
          return slash >= 0 && copy[1].substring(0,slash+1).equals(copy[2])
              && file.getParent().equals(Path.of(copy[2]))
              && file.getFileSystem().getPathMatcher("glob:"+copy[1].substring(slash+1)).matches(file.getFileName());
        });
        if (!staged) throw new AssertionError("Missing Docker build input "+file);
        var entry = jar.getEntry("BOOT-INF/classes/"+input.getValue());
        if (entry == null || !Arrays.equals(Files.readAllBytes(file),jar.getInputStream(entry).readAllBytes()))
          throw new AssertionError("Missing or different image resource "+input.getValue());
      }
    }
    System.out.println("Verified "+inputs.size()+" runtime resources");
  }
}
