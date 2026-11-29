import javax.tools.ToolProvider;
import java.nio.file.*;
import java.net.*;
import java.util.*;
public class RunSelfTest {
    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args.length==0?"recognition":args[0]);
        String target=args.length>1?args[1]:"21";
        if (!Set.of("17","21").contains(target)) throw new IllegalArgumentException("target 17 or 21");
        if(Runtime.version().feature()<21) throw new IllegalStateException("JDK 21+ required");
        int expectedMajor=44+Integer.parseInt(target);
        Path output=Files.createTempDirectory("sport-compile");
        try {
            int exit=ToolProvider.getSystemJavaCompiler().run(null,null,null,
                "-source",target,"-target",target,"-d",output.toString(),
                dir.resolve("SportRecognition.java").toString(),
                dir.resolve("SportFeatureExtractor.java").toString(),
                dir.resolve("SportIntelligence.java").toString(),
                dir.resolve("PhoneGpsContext.java").toString(),
                dir.resolve("BandStepPatterns.java").toString(),
                dir.resolve("SportRecognitionSelfTest.java").toString());
            if(exit!=0) throw new IllegalStateException("compilation failed");
            try(var files=Files.walk(output)) {
                for(Path p:files.filter(x->x.toString().endsWith(".class")).toList()) {
                    byte[] header=Files.readAllBytes(p);
                    int major=((header[6]&255)<<8)|(header[7]&255);
                    if(major!=expectedMajor) throw new IllegalStateException("wrong class version: "+p);
                }
            }
            System.out.println("JDK "+Runtime.version()+"; target "+target+"; class major "+expectedMajor);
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
