import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.*;

/** Run against /app/application.jar copied from the final image. */
class ImageResources {
  public static void main(String[] args) throws Exception {
    var resources = Path.of("src/main/resources");
    var inputs = new LinkedHashMap<Path,String>();
    try (var files = Files.walk(resources)) {
      files.filter(Files::isRegularFile).forEach(file ->
          inputs.put(file, resources.relativize(file).toString().replace('\\','/')));
    }
    // Use Maven's runtime resource declarations, independently of Docker COPY and JAR contents.
    var factory = DocumentBuilderFactory.newDefaultInstance();
    factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING,true);
    var pom = factory.newDocumentBuilder().parse(Path.of("pom.xml").toFile());
    var xpath = XPathFactory.newInstance().newXPath();
    var includes = xpath.evaluateExpression(
        "/project/build/resources/resource[targetPath='contracts']/includes/include",pom,XPathNodes.class);
    if (includes.size()==0) throw new AssertionError("Missing runtime contracts in pom.xml");
    for (var include : includes) {
      var directory = Path.of(xpath.evaluate("../../directory",include));
      var pattern = include.getTextContent().strip();
      try (var files = Files.newDirectoryStream(directory,pattern)) {
        int count = 0;
        for (var file : files) {
          inputs.put(file,"contracts/"+file.getFileName());
          count++;
        }
        if (count==0) throw new AssertionError("Missing runtime contract "+directory+"/"+pattern);
      }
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
