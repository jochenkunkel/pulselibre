package de.pulselibre.activities.recognition;

import java.nio.file.*;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Comparator;
import static de.pulselibre.activities.recognition.SportRecognition.*;
import static de.pulselibre.activities.recognition.SportRecognition.Feature.*;

public final class SportRecognitionSelfTest {
    static int checks;
    static void check(boolean b, String message) { checks++; if(!b) throw new AssertionError(message); }
    static Vector walking(double speed) {
        return new Vector().put(LOG_DURATION,3.5).put(SPEED_MEDIAN,speed).put(STEP_RATE,100)
            .put(HR_ABOVE_REST,30).put(MOVING_FRACTION,.9);
    }
    static Vector indoor(double pulse) {
        return new Vector().put(LOG_DURATION,3.5).put(STEP_RATE,0).put(HR_ABOVE_REST,pulse)
            .put(HR_IQR,10).put(CADENCE,70);
    }
    public static void main(String[] args) throws Exception {
        check(FIT_IDS.size()==83,"catalog completeness");
        check(!selectable(254)&&!selectable(255)&&!selectable(50),"special/unknown");
        check(frequentSports(Map.of("a",11,"b",11,"c",2,"d",0,"e",255,"f",1),
            Comparator.naturalOrder()).equals(Arrays.asList(11,1,2)),"frequency and deterministic ties");
        Learner l=new Learner();
        check(l.match("x",11,2,walking(1.3)).assigned==11,"manual precedence");
        check(l.match("x",null,2,walking(1.3)).assigned==2,"device precedence");
        check(l.match("x",null,255,null).source==Source.UNKNOWN,"invalid code");
        check(l.match("x",null,0,walking(1.3)).candidates.get(0).sport==11,"walk rule");
        check(l.match("x",null,0,walking(1.3)).assigned==null,"rule not assignment");
        check(l.match("x",null,null,new Vector().put(LOG_DURATION,4).put(HR_ABOVE_REST,50).put(HR_IQR,8))
            .candidates.isEmpty(),"duration and pulse insufficient");
        l.confirm("a",2,indoor(50)); l.confirm("b",2,indoor(52));
        check(l.match("x",null,null,indoor(51)).candidates.isEmpty(),"minimum examples");
        l.confirm("c",2,indoor(49));
        Result result=l.match("x",null,null,indoor(51));
        check(result.candidates.get(0).sport==2 && result.source==Source.PERSONAL,"learn indoor");
        check(result.assigned==null,"learned result advisory");
        check(l.match("a",null,null,indoor(50)).candidates.isEmpty(),"no self-match");
        check(l.snapshot().size()==3,"prediction does not train");
        l.confirm("a",4,indoor(50));
        check(l.snapshot().size()==3 && l.match("x",null,null,indoor(51)).candidates.isEmpty(),"relabel replaces");
        l.confirm("a",2,indoor(50)); l.remove("b");
        check(l.match("x",null,null,indoor(51)).candidates.isEmpty(),"delete removes training");
        l.confirm("b",2,indoor(52));
        l.confirm("sensitive",45,indoor(50));
        check(l.snapshot().size()==3,"explicit-only policy");
        Path tmp=Files.createTempDirectory("pulselibre-recognition-test");
        try {
            Path file=tmp.resolve("model.bin"); save(file,l); Learner loaded=new Learner(); load(file,loaded);
            check(loaded.match("x",null,null,indoor(51)).candidates.get(0).sport==2,"round-trip");
            Files.write(file,new byte[]{1,2,3});
            try {load(file,loaded);throw new AssertionError("accepted corrupt");} catch(java.io.IOException expected) {}
            check(loaded.snapshot().size()==3,"corrupt load does not erase model");
            loaded.clear();check(loaded.snapshot().isEmpty(),"reset");
        } finally {Files.deleteIfExists(tmp.resolve("model.bin"));Files.deleteIfExists(tmp);}
        List<SportFeatureExtractor.Window> windows=Arrays.asList(
            new SportFeatureExtractor.Window(0,60,1.3,100.0,78.0,2.0,100.0,null,null,null,null),
            new SportFeatureExtractor.Window(60,120,1.5,110.0,90.0,3.0,105.0,null,null,null,null));
        Vector v=SportFeatureExtractor.extract(120,70.0,windows);
        check(Math.abs(v.get(STEP_RATE)-105)<1e-9,"step rate");
        check(v.get(CADENCE)==null&&v.get(RESPIRATION)==null,"missing preserved");
        check(l.match("z",null,null,v).candidates.get(0).sport==11,"extract and match");
        Vector sparse=SportFeatureExtractor.extract(600,70.0,windows);
        check(sparse.get(STEP_RATE)==null&&sparse.get(SPEED_MEDIAN)==null,"coverage gate");
        try { SportFeatureExtractor.extract(120,70.0,Arrays.asList(windows.get(0),windows.get(0)));
            throw new AssertionError("overlap accepted"); } catch(IllegalArgumentException expected) {}
        check(true,"overlap rejection");
        for(int id:FIT_IDS) {
            check(policy(id)!=null,"policy "+id);
            if(selectable(id)) {
                check(l.match("x",id,null,null).assigned==id,"manual catalog "+id);
                if(id!=0) check(l.match("x",null,id,null).assigned==id,"FIT catalog "+id);
            }
        }
        check(l.match("x",null,999,null).assigned==null,"future code not guessed");
        Learner bounded=new Learner();
        for(int i=0;i<MAX_EXAMPLES+3;i++) bounded.confirm("example-"+i,11,walking(1.3));
        check(bounded.snapshot().size()==MAX_EXAMPLES,"bounded model");
        check(bounded.snapshot().stream().noneMatch(e->e.key.equals("example-0")),"oldest example evicted");
        Vector mutable=walking(1.3);
        bounded.confirm("mutable",11,mutable);
        mutable.put(SPEED_MEDIAN,99);
        check(bounded.snapshot().stream().filter(e->e.key.equals("mutable")).findFirst().orElseThrow()
            .vector.get(SPEED_MEDIAN)==1.3,"training copy isolation");
        try { bounded.restore(Arrays.asList(bounded.snapshot().get(0),bounded.snapshot().get(0)));
              throw new AssertionError("duplicate restore accepted"); } catch(IllegalArgumentException expected) {}
        check(bounded.snapshot().size()==MAX_EXAMPLES,"failed restore preserves model");
        Vector invalid=SportFeatureExtractor.extract(60,70.0,List.of(
            new SportFeatureExtractor.Window(0,60,Double.NaN,-1.0,null,null,255.0,null,null,null,null)));
        check(invalid.size()==1,"invalid features excluded");
        Vector justZero=SportFeatureExtractor.extract(60,70.0,List.of(
            new SportFeatureExtractor.Window(0,60,0.0,0.0,0.0,null,80.0,null,null,null,null)));
        check(justZero.get(STEP_RATE)==0.0 && justZero.get(SPEED_MEDIAN)==0.0,"valid zero preserved");
        check(new Learner().match("zero",null,null,justZero).candidates.isEmpty(),"stationary no rule");
        Vector gap=SportFeatureExtractor.extract(180,70.0,List.of(
            new SportFeatureExtractor.Window(0,60,1.3,null,null,null,null,null,null,null,null),
            new SportFeatureExtractor.Window(120,180,0.0,null,null,null,null,null,null,null,null)));
        check(gap.get(STOP_RATE)==0.0,"gap not counted as stop");
        Learner competing=new Learner();
        for(int i=0;i<3;i++) {
            competing.confirm("cycling-"+i,2,indoor(50+i));
            competing.confirm("gym-"+i,4,indoor(50+i));
        }
        Result ambiguous=competing.match("new",null,null,indoor(51));
        check(ambiguous.assigned==null&&ambiguous.candidates.size()==2,"ambiguity remains advisory");
        check(ambiguous.candidates.get(0).score==ambiguous.candidates.get(1).score,"equal evidence equal scores");
        System.out.println("PASS: "+checks+" checks");
    }
}
