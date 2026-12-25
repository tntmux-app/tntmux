import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.gradle.wrapper.GradleWrapperMain;

/** Checks the wrapper's cache namespace before the official bootstrap can reuse a distribution. */
public final class GradleWrapper {
  public static void main(String[] args) throws Exception {
    Path jar =
        Path.of(GradleWrapperMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    Properties pins = new Properties();
    try (InputStream stream = Files.newInputStream(jar.resolveSibling("gradle-wrapper.properties"))) {
      pins.load(stream);
    }
    String checksum = pins.getProperty("distributionSha256Sum", "");
    String path = "wrapper/dists/" + checksum;
    if (!checksum.matches("[0-9a-f]{64}")
        || !path.equals(pins.getProperty("distributionPath"))
        || !path.equals(pins.getProperty("zipStorePath"))) {
      throw new IllegalStateException(
          "Gradle distributionPath and zipStorePath must equal wrapper/dists/<distributionSha256Sum>");
    }
    GradleWrapperMain.main(args);
  }
}
