import javax.tools.ToolProvider;
import java.nio.file.*;
import java.net.*;
import java.util.*;
public class RunSelfTest {
    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args.length==0?"recognition":args[0]);
        Path output=Files.createTempDirectory("sport-compile");
        try {
            int exit=ToolProvider.getSystemJavaCompiler().run(null,null,null,
                "-source","17","-target","17","-d",output.toString(),
                dir.resolve("SportRecognition.java").toString(),
                dir.resolve("SportFeatureExtractor.java").toString(),
                dir.resolve("SportRecognitionSelfTest.java").toString());
            if(exit!=0) throw new IllegalStateException("compilation failed");
            try(URLClassLoader cl=new URLClassLoader(new URL[]{output.toUri().toURL()})) {
                cl.loadClass("de.pulselibre.activities.recognition.SportRecognitionSelfTest")
                    .getMethod("main",String[].class).invoke(null,(Object)new String[0]);
            }
        } finally {
            try(java.util.stream.Stream<Path> paths=Files.walk(output)) {
                for(Path p:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(p);
            }
        }
    }
}
