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
        advancedChecks();
        version21Checks();
        version22Checks();
        version23Checks();
        System.out.println("PASS: "+checks+" checks");
    }
    static Vector temporal(double offset, boolean reversed) {
        Vector v=new Vector().put(LOG_DURATION,4).put(STEP_RATE,0).put(CADENCE,70)
            .put(HR_ABOVE_REST,50).put(HR_IQR,15);
        for(int i=0;i<8;i++)v.put(Feature.valueOf("HR_BIN_"+i),100+offset+10*(reversed?7-i:i));
        return v;
    }
    static Vector distinct(int sport,double jitter) {
        return new Vector().put(LOG_DURATION,4).put(SPEED_MEDIAN,sport==11?1.3+jitter:5+jitter)
            .put(STEP_RATE,sport==11?105+jitter:8+jitter).put(CADENCE,sport==11?100:75)
            .put(HR_ABOVE_REST,sport==11?25:55);
    }
    static int top(Result r){return r.candidates.isEmpty()?-1:r.candidates.get(0).sport;}
    static void advancedChecks() throws Exception {
        Vector rising=temporal(0,false),falling=temporal(0,true);
        check(SportIntelligence.temporalDistance(rising,rising)==0,"DTW identity");
        check(SportIntelligence.temporalDistance(rising,falling)>.5,"DTW distinguishes order");
        check(Double.isNaN(SportIntelligence.temporalDistance(rising,indoor(50))),"DTW does not invent missing series");
        Learner temporal=new Learner();
        for(int i=0;i<8;i++){temporal.confirm("rise-"+i,4,temporal(i*.1,false));temporal.confirm("fall-"+i,62,temporal(i*.1,true));}
        check(top(temporal.match("heldout",null,null,falling))==62,"temporal evidence resolves tied summaries");
        check(temporal.match("heldout",null,null,falling).assigned==null,"never silent assignment");
        for(int id:FIT_IDS)check(SportIntelligence.family(id)!=null,"family mapping");
        List<SportFeatureExtractor.Window> bins=new java.util.ArrayList<>();
        for(int i=0;i<8;i++)bins.add(new SportFeatureExtractor.Window(i*60,(i+1)*60,1.0+i*.1,
            100.0,60.0,null,100.0+i*5,null,null,null,null));
        Vector extracted=SportFeatureExtractor.extract(480,70.0,bins);
        check(extracted.get(HR_BIN_0)==100&&extracted.get(HR_BIN_7)==135,"ordered temporal extraction");
        check(Math.abs(extracted.get(HR_CHANGE)-5)<1e-9,"adjacent change");
        bins.remove(3);
        Vector missing=SportFeatureExtractor.extract(480,70.0,bins);
        check(missing.get(HR_BIN_3)==null,"missing temporal bin");
        check(Double.isNaN(SportIntelligence.temporalDistance(
            new Vector().put(HR_BIN_0,100),missing)),"partial temporal comparison rejected");
        Path dir=Files.createTempDirectory("sport-v2-test");
        try {
            Path file=dir.resolve("v2.bin");save(file,temporal);Learner restored=new Learner();load(file,restored);
            check(top(restored.match("heldout",null,null,falling))==62,"temporal persistence");
            // Handwritten v1 fixture: old feature names and the original binary layout.
            try(java.io.DataOutputStream out=new java.io.DataOutputStream(Files.newOutputStream(file))){
                out.writeInt(0x504C5352);out.writeInt(1);out.writeInt(1);
                out.writeUTF("old");out.writeInt(11);out.writeInt(3);
                out.writeUTF("LOG_DURATION");out.writeDouble(4);
                out.writeUTF("STEP_RATE");out.writeDouble(100);
                out.writeUTF("SPEED_MEDIAN");out.writeDouble(1.3);
            }
            load(file,restored);check(restored.snapshot().size()==1&&restored.snapshot().get(0).vector.get(HR_BIN_0)==null,"v1 migration");
        } finally {Files.deleteIfExists(dir.resolve("v2.bin"));Files.deleteIfExists(dir);}
        Learner simple=new Learner();
        for(int i=0;i<8;i++){simple.confirm("walk-"+i,11,distinct(11,i*.01));simple.confirm("bike-"+i,2,distinct(2,i*.01));}
        Map<Integer,List<Example>> groups=new java.util.TreeMap<>();
        for(Example e:simple.snapshot())groups.computeIfAbsent(e.sport,k->new java.util.ArrayList<>()).add(e);
        Map<Integer,Double> votes=SportIntelligence.forest(distinct(11,.035),groups);
        check(votes.getOrDefault(11,0.0)>votes.getOrDefault(2,0.0),"forest learns separable examples");
        check(votes.equals(SportIntelligence.forest(distinct(11,.035),groups)),"forest repeatability");
        // Synthetic whole-session comparison: 20 distinct held-out sessions per scenario.
        // Not a device accuracy estimate; fixtures explicitly test separability and temporal ambiguity.
        int[] hits=new int[5];int[] temporalHits=new int[5];int n=0;
        for(int i=0;i<20;i++){
            int label=i%2==0?11:2, timeLabel=i%2==0?4:62;
            Vector q=distinct(label,.15+i*.005),t=temporal(.25+i*.025,timeLabel==62);
            if(top(simple.matchBaseline("test-"+i,null,null,q))==label)hits[0]++;
            if(top(temporal.matchBaseline("test-"+i,null,null,t))==timeLabel)temporalHits[0]++;
            int m=1;
            for(SportIntelligence.Mode mode:SportIntelligence.Mode.values()){
                if(top(SportIntelligence.rank("test-"+i,q,simple.snapshot(),List.of(),mode))==label)hits[m]++;
                if(top(SportIntelligence.rank("test-"+i,t,temporal.snapshot(),List.of(),mode))==timeLabel)temporalHits[m]++;
                m++;
            }
            n++;
        }
        System.out.println("Synthetic holdout (baseline, adaptive, DTW, forest-gated, hybrid), n="+n+" per scenario");
        System.out.println("Separated summaries: "+Arrays.toString(hits));
        System.out.println("Identical summaries, different time order: "+Arrays.toString(temporalHits));
        check(hits[4]==n,"hybrid separable holdout");
        check(temporalHits[4]>temporalHits[0]&&temporalHits[4]==n,"hybrid temporal holdout");
        Vector outlier=new Vector().put(LOG_DURATION,20).put(SPEED_MEDIAN,100).put(STEP_RATE,300).put(CADENCE,300).put(HR_ABOVE_REST,200);
        check(SportIntelligence.rank("unknown",outlier,simple.snapshot(),List.of()).candidates.isEmpty(),"forest cannot bypass distance gate");
    }
    static void version21Checks() throws Exception {
        Learner l=new Learner();
        Vector gpsOnly=new Vector().put(LOG_DURATION,4).put(SPEED_MEDIAN,1.2).put(SPEED_P90,1.6)
            .put(SPEED_IQR,.2).put(DISTANCE_PER_MINUTE,70);
        l.confirm("gps",11,gpsOnly);
        check(l.snapshot().isEmpty(),"GPS derivatives are one signal group");
        check(l.match("gps",null,null,gpsOnly).decision==Result.Decision.UNKNOWN,"single signal abstains");
        Vector low=walking(1.3).put(STEP_RATE,100,.3).put(HR_ABOVE_REST,30,.3);
        check(l.match("low",null,null,low).candidates.isEmpty(),"low coverage cannot satisfy independent groups");
        Vector a=walking(1.3), b=walking(1.3);
        for(int i=0;i<3;i++){l.confirm("a-"+i,11,a);l.confirm("b-"+i,17,b);}
        check(l.match("q",null,null,a).decision==Result.Decision.AMBIGUOUS,"explicit ambiguity");
        l.remove("b-0");l.remove("b-1");l.remove("b-2");
        check(l.match("q",null,null,a).decision==Result.Decision.SUGGESTED,"cache invalidated by deletion");
        l.clear();check(l.match("q",null,null,indoor(50)).decision==Result.Decision.UNKNOWN,"cache invalidated by reset");
        Learner balanced=new Learner();
        for(int i=0;i<3;i++)balanced.confirm("rare-"+i,5,indoor(50));
        for(int i=0;i<MAX_EXAMPLES+5;i++)balanced.confirm("common-"+i,11,walking(1.3));
        check(balanced.snapshot().stream().filter(e->e.sport==5).count()==3,"rare class retained under frequent additions");
        check(balanced.snapshot().size()==MAX_EXAMPLES,"balanced global bound");
        Vector weak=walking(1.3).put(SPEED_MEDIAN,1.3,.51).put(STEP_RATE,100,.51)
            .put(HR_ABOVE_REST,30,.51).put(MOVING_FRACTION,.9,.51);
        balanced.confirm("weak",11,weak);
        check(balanced.snapshot().stream().noneMatch(e->e.key.equals("weak")),"weak reference evicted before better coverage");
        Learner styles=new Learner();
        Vector near=distinct(2,0), far=distinct(11,0);
        for(int i=0;i<3;i++){styles.confirm("fast-"+i,2,near);styles.confirm("slow-"+i,2,far);}
        check(top(styles.match("new",null,null,near))==2,"fast subprofile");
        check(styles.match("new",null,null,far).candidates.stream().anyMatch(c->c.sport==2),"slow subprofile retained");
        List<SportFeatureExtractor.Window> fine=new java.util.ArrayList<>();
        for(int i=0;i<16;i++)fine.add(new SportFeatureExtractor.Window(i*30,(i+1)*30,1.3,50.0,39.0,
            null,i%2==0?90.0:150.0,null,null,null,null));
        Vector full=SportFeatureExtractor.extract(480,70.0,fine);
        check(full.get(HR_FINE_0)==90&&full.get(HR_FINE_1)==150,"fine profile exposes intra-coarse variation");
        check(full.get(HR_BIN_0)==120,"coarse profile averages fine variation");
        check(full.reliability(HR_FINE_0)==1,"observed coverage retained");
        fine.remove(1);
        Vector partial=SportFeatureExtractor.extract(480,70.0,fine);
        check(partial.get(HR_FINE_1)==null,"fine gap stays missing");
        check(partial.reliability(HR_IQR)<1,"summary coverage reflects gap");
        Path dir=Files.createTempDirectory("sport-v3-test");
        try{
            Path file=dir.resolve("v3.bin");
            Learner saved=new Learner();saved.confirm("full",11,full);save(file,saved);
            Learner restored=new Learner();load(file,restored);
            check(restored.snapshot().get(0).vector.get(HR_FINE_1)==150,"V3 fine persistence");
            check(restored.snapshot().get(0).vector.reliability(HR_FINE_1)==1,"V3 reliability persistence");
        }finally{Files.deleteIfExists(dir.resolve("v3.bin"));Files.deleteIfExists(dir);}
        long start=System.nanoTime();balanced.match("benchmark",null,null,walking(1.3));long cold=System.nanoTime()-start;
        start=System.nanoTime();for(int i=0;i<10;i++)balanced.match("benchmark",null,null,walking(1.3));
        double warm=(System.nanoTime()-start)/10e6;
        System.out.printf(java.util.Locale.ROOT,"512-reference local timing: cold %.2f ms; warm mean %.2f ms%n",cold/1e6,warm);
    }
    static List<PhoneGpsContext.Fix> phoneTrack(int kind,double accuracy){
        List<PhoneGpsContext.Fix> fixes=new java.util.ArrayList<>();
        for(int i=0;i<=60;i++){
            double x=kind==0?Math.sin(i)*.4:kind==1?i*15:kind==2?(i%8<4?i%8:8-i%8)*8:i*3.5;
            double y=kind==2?(i%12<6?i%12:12-i%12)*5:0;
            fixes.add(new PhoneGpsContext.Fix(i*5,48+y/111195.0,11+x/(111195.0*Math.cos(Math.toRadians(48))),accuracy));
        }
        return fixes;
    }
    static List<SportFeatureExtractor.Window> athlete(double stepRate,double hr,Double cadence){
        List<SportFeatureExtractor.Window> out=new java.util.ArrayList<>();
        for(int i=0;i<60;i++)out.add(new SportFeatureExtractor.Window(i*5,(i+1)*5,
            null,stepRate/12,null,null,hr,cadence,null,null,null));
        return out;
    }
    static void version22Checks() throws Exception {
        var stationary=phoneTrack(0,3);
        var moving=phoneTrack(1,1);
        var court=phoneTrack(2,1);
        var slow=phoneTrack(3,.5);
        var absent=List.<PhoneGpsContext.Fix>of();
        var unknown=PhoneGpsContext.Placement.UNKNOWN;
        var carried=PhoneGpsContext.Placement.CARRIED;
        var aside=PhoneGpsContext.Placement.LEFT_ASIDE;
        check(PhoneGpsContext.analyze(300,stationary,unknown).observed()==PhoneGpsContext.Observed.STATIONARY,"phone stationary context");
        check(PhoneGpsContext.analyze(300,moving,carried).observed()==PhoneGpsContext.Observed.MOBILE,"moving phone context");
        check(PhoneGpsContext.analyze(300,court,carried).observed()==PhoneGpsContext.Observed.CONFINED,"confined court context");
        check(PhoneGpsContext.analyze(300,slow,carried).observed()==PhoneGpsContext.Observed.MOBILE,"slow carried phone");
        check(PhoneGpsContext.analyze(300,phoneTrack(0,40),unknown).observed()==PhoneGpsContext.Observed.UNAVAILABLE,"poor accuracy rejected");
        check(PhoneGpsContext.analyze(300,absent,unknown).observed()==PhoneGpsContext.Observed.UNAVAILABLE,"no GPS missing");
        Vector tennis=PhoneGpsContext.extract(300,60.0,athlete(95,140,null),stationary,aside);
        check(tennis.get(SPEED_MEDIAN)==null&&tennis.get(STEP_RATE)!=null,"left phone does not imply athlete stationary");
        check(tennis.get(PHONE_STATIONARY_FRACTION)>.9&&tennis.get(PHONE_LEFT_HINT)==1,"stationary evidence remains phone context");
        check(tennis.get(PHONE_ACTIVE_STATIONARY_FRACTION)>.9,"band active while phone stationary");
        Vector golf=PhoneGpsContext.extract(300,60.0,athlete(70,95,null),slow,carried);
        check(golf.get(SPEED_MEDIAN)!=null&&golf.get(PHONE_EXTENT_M)>100,"confirmed carried usable speed evidence");
        check(golf.get(PHONE_ACTIVE_MOVING_FRACTION)>.9,"band and phone activity overlap");
        Vector unknownMoving=PhoneGpsContext.extract(300,60.0,athlete(70,95,null),moving,unknown);
        check(unknownMoving.get(SPEED_MEDIAN)==null&&unknownMoving.get(PHONE_PATH_PER_MIN)>0,"unknown placement no person GPS speed");
        Vector spinning=PhoneGpsContext.extract(300,60.0,athlete(0,150,80.0),stationary,carried);
        check(spinning.get(SPEED_MEDIAN)==null&&spinning.get(CADENCE)==80.0,"stationary phone still supports cycling cadence");
        check(spinning.get(PHONE_ACTIVE_STATIONARY_FRACTION)>.9,"band cadence while phone stationary");
        Vector noGps=PhoneGpsContext.extract(300,60.0,athlete(95,140,null),absent,unknown);
        check(noGps.get(PHONE_STATIONARY_FRACTION)==null&&noGps.get(PHONE_PATH_PER_MIN)==null,"missing is not stationary");
        check(new Learner().match("unknown",null,null,tennis).assigned==null,"context cannot assign sport");
        check(new Learner().match("unknown",null,null,tennis).candidates.isEmpty(),"context alone cannot invent tennis");
        check(SportIntelligence.signalGroups(tennis)==2,"phone context not an independent athlete signal");
        for(int id:FIT_IDS)check(PhoneGpsContext.expectation(id)!=null,"phone expectation catalog "+id);
        Learner sports=new Learner();
        for(int i=0;i<3;i++){sports.confirm("tennis-"+i,8,tennis);sports.confirm("spin-"+i,2,spinning);sports.confirm("golf-"+i,25,golf);}
        check(top(sports.match("new-tennis",null,null,tennis))==8,"learn tennis despite parked phone");
        check(top(sports.match("new-spin",null,null,spinning))==2,"learn spin as cycling despite parked phone");
        check(sports.match("new-golf",null,null,golf).candidates.stream().anyMatch(c->c.sport==25),"learn moving phone golf");
        check(sports.match("changed-phone",null,null,noGps).candidates.stream().anyMatch(c->c.sport==8),"GPS absence does not eliminate learned tennis");
        Learner courtSports=new Learner();
        for(int i=0;i<3;i++){
            courtSports.confirm("tennis-"+i,8,tennis);
            courtSports.confirm("basketball-"+i,6,tennis);
            courtSports.confirm("football-"+i,7,tennis);
        }
        Result courtResult=courtSports.match("court",null,null,tennis);
        check(courtResult.decision==Result.Decision.AMBIGUOUS&&courtResult.candidates.size()==3,"parked phone cannot distinguish court sports");
        List<PhoneGpsContext.Fix> gap=new java.util.ArrayList<>(moving.subList(0,3));gap.addAll(moving.subList(56,61));
        check(PhoneGpsContext.analyze(300,gap,carried).observed()==PhoneGpsContext.Observed.UNAVAILABLE,"no bridge over gap");
        try{PhoneGpsContext.analyze(300,List.of(moving.get(1),moving.get(0)),carried);throw new AssertionError("unordered");}
        catch(IllegalArgumentException expected){}
        check(true,"unordered GPS rejected");
        Path dir=Files.createTempDirectory("sport-v4-test");
        try{
            Path file=dir.resolve("v4.bin");save(file,sports);Learner restored=new Learner();load(file,restored);
            check(top(restored.match("new-tennis",null,null,tennis))==8,"V4 phone context persistence");
            check(restored.snapshot().get(0).vector.get(PHONE_LEFT_HINT)==1,"placement hint persisted only as summary");
        }finally{Files.deleteIfExists(dir.resolve("v4.bin"));Files.deleteIfExists(dir);}
    }
    static List<SportFeatureExtractor.Window> patternedSteps(int kind){
        // Same 30-second mean, different within-bin step dynamics. Synthetic examples only.
        int[][] rates={{0,0,180,180,60,60},{0,156,0,156,0,168},{84,84,72,84,84,72}};
        List<SportFeatureExtractor.Window> out=new java.util.ArrayList<>();
        for(int i=0;i<96;i++)out.add(new SportFeatureExtractor.Window(i*5,(i+1)*5,
            null,rates[kind][i%6]/12.0,null,null,140.0,null,null,null,null));
        return out;
    }
    static void version23Checks() throws Exception{
        for(int id:FIT_IDS)check(BandStepPatterns.expectation(id)!=null,"step policy catalog "+id);
        var increments=BandStepPatterns.increments(List.of(
            new BandStepPatterns.CounterSample(0,100,1),new BandStepPatterns.CounterSample(5,110,1),
            new BandStepPatterns.CounterSample(10,110,1),new BandStepPatterns.CounterSample(15,1,2),
            new BandStepPatterns.CounterSample(20,5,2),new BandStepPatterns.CounterSample(90,30,2),
            new BandStepPatterns.CounterSample(95,1000,2)));
        check(increments.size()==3,"reset, long gap and implausible counter delta rejected");
        check(increments.get(0).increment()==10&&increments.get(1).increment()==0&&increments.get(2).increment()==4,"increments and actual zero");
        check(BandStepPatterns.increments(List.of(new BandStepPatterns.CounterSample(0,100,1),
            new BandStepPatterns.CounterSample(5,1,1))).isEmpty(),"unmarked decrease excluded");
        try{BandStepPatterns.increments(List.of(new BandStepPatterns.CounterSample(0,1,1),
            new BandStepPatterns.CounterSample(0,2,1)));throw new AssertionError("duplicate");}
        catch(IllegalArgumentException expected){}
        check(true,"duplicate counter timestamp rejected");
        List<PhoneGpsContext.Fix> phone=new java.util.ArrayList<>();
        for(int i=0;i<=96;i++)phone.add(new PhoneGpsContext.Fix(i*5,48,11,2));
        Vector[] profiles=new Vector[3];int[] ids={8,6,7};
        Learner learned=new Learner();
        for(int k=0;k<3;k++){
            profiles[k]=PhoneGpsContext.extract(480,60.0,patternedSteps(k),phone,PhoneGpsContext.Placement.LEFT_ASIDE);
            check(Math.abs(profiles[k].get(STEP_RATE)-80)<1e-9,"same mean steps "+k);
            check(profiles[k].get(SPEED_MEDIAN)==null,"no phone velocity "+k);
            for(int i=0;i<3;i++)learned.confirm("court-"+k+"-"+i,ids[k],profiles[k]);
        }
        check(profiles[0].get(STEP_ACTIVE_FRACTION)<profiles[2].get(STEP_ACTIVE_FRACTION),"burst vs continuous step duty");
        check(profiles[1].get(STEP_STARTS_PER_MIN)>profiles[0].get(STEP_STARTS_PER_MIN),"different interruption frequency");
        check(profiles[2].get(STEP_HIGH_RATE_FRACTION)==0,"moderate step pattern");
        int baseline=0,v23=0;
        for(int k=0;k<3;k++){
            if(top(learned.matchBaseline("held-out-"+k,null,null,profiles[k]))==ids[k])baseline++;
            Result r=learned.match("held-out-"+k,null,null,profiles[k]);
            if(top(r)==ids[k])v23++;
            check(r.assigned==null,"still advisory "+k);
        }
        System.out.println("Synthetic parked-phone, equal step-average profiles: baseline "+baseline+"/3; V2.3 "+v23+"/3");
        check(v23==3&&v23>baseline,"step dynamics add discriminative evidence");
        List<SportFeatureExtractor.Window> coarse=List.of(
            new SportFeatureExtractor.Window(0,60,null,80.0,null,null,120.0,null,null,null,null),
            new SportFeatureExtractor.Window(60,120,null,80.0,null,null,120.0,null,null,null,null));
        Vector co=SportFeatureExtractor.extract(120,60.0,coarse);
        check(co.get(STEP_RATE)==80&&co.get(STEP_STARTS_PER_MIN)==null,"coarse windows do not fake bursts");
        List<SportFeatureExtractor.Window> missing=new java.util.ArrayList<>(patternedSteps(0));
        missing.remove(2);missing.remove(2);
        Vector gap=SportFeatureExtractor.extract(480,60.0,missing);
        check(gap.reliability(STEP_ACTIVE_FRACTION)<1,"missing step coverage");
        check(SportIntelligence.signalGroups(profiles[0])==2,"step derivatives do not create extra sensor groups");
        Vector zero=SportFeatureExtractor.extract(300,60.0,athlete(0,150,80.0));
        check(zero.get(STEP_ZERO_FRACTION)==1&&zero.get(STEP_RATE_CV)==null,"zero steps retained for cycling; no fake variation");
        Learner legacy=new Learner();
        Vector old=new Vector().put(LOG_DURATION,Math.log1p(8)).put(STEP_RATE,80).put(HR_ABOVE_REST,80).put(HR_IQR,0);
        for(int i=0;i<3;i++)legacy.confirm("old-"+i,8,old);
        check(legacy.match("new",null,null,profiles[0]).candidates.stream().anyMatch(c->c.sport==8),"legacy examples remain comparable");
        Path dir=Files.createTempDirectory("sport-v5-test");
        try{
            Path file=dir.resolve("v5.bin");save(file,learned);Learner restored=new Learner();load(file,restored);
            check(top(restored.match("new",null,null,profiles[1]))==6,"step pattern persistence");
        }finally{Files.deleteIfExists(dir.resolve("v5.bin"));Files.deleteIfExists(dir);}
    }
}
