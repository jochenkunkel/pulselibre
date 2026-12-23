package de.pulselibre.activities.recognition;

import java.util.*;
import static java.lang.Math.*;
import static de.pulselibre.activities.recognition.SportRecognition.Feature.*;

/**
 * Band step dynamics independent of phone GPS. These are interval-rate patterns, not
 * accelerometer gait, foot-strike timing, sprints or sport-specific ground truth.
 */
public final class BandStepPatterns {
    private BandStepPatterns(){}
    private static final double MAX_COUNTER_GAP=60, MAX_FINE_WINDOW=30;
    private static final double ACTIVE_RATE=12, HIGH_RATE=120;
    public enum Expectation { STEP_DOMINANT, INTERMITTENT, LOW_OR_OPTIONAL, VARIABLE, SPECIAL }
    /** Broad, non-exclusive hypotheses only; actual individual patterns are learned from confirmations. */
    public static Expectation expectation(int sport){
        if(!SportRecognition.learnable(sport))return Expectation.SPECIAL;
        return switch(sport){
            case 1,11,16,17,35,48 -> Expectation.STEP_DOMINANT;
            case 6,7,8,9,25,49,64,69,70,71,72,73,74,75,87 -> Expectation.INTERMITTENT;
            case 2,5,12,13,14,15,19,21,30,32,33,37,38,39,40,41,42,43,44,
                 58,59,65,66,67,76,77,78,88 -> Expectation.LOW_OR_OPTIONAL;
            default -> Expectation.VARIABLE;
        };
    }
    /** Tiny positive bonus only; never rejects or creates a sport from its step prior. */
    static double compatibility(int sport,SportRecognition.Vector v){
        Double active=v.get(STEP_ACTIVE_FRACTION),starts=v.get(STEP_STARTS_PER_MIN),zero=v.get(STEP_ZERO_FRACTION);
        if(v.reliability(STEP_ACTIVE_FRACTION)<.7||active==null)return 0;
        return switch(expectation(sport)){
            case STEP_DOMINANT -> active>=.7?.015:0;
            case INTERMITTENT -> starts!=null&&v.reliability(STEP_STARTS_PER_MIN)>=.7&&starts>=1&&active>=.2&&active<=.85?.015:0;
            case LOW_OR_OPTIONAL -> zero!=null&&v.reliability(STEP_ZERO_FRACTION)>=.7&&zero>=.7?.015:0;
            default -> 0;
        };
    }
    /** A caller-supplied counter epoch changes at known day/device/reset boundaries. */
    public record CounterSample(double seconds,long count,long epoch) {}
    public record StepInterval(double startSeconds,double endSeconds,long increment) {}
    private record Rate(double value,double seconds){}
    /** No redistribution over unknown intervals; no zero from a missing sample. */
    public static List<StepInterval> increments(List<CounterSample> samples){
        Objects.requireNonNull(samples);
        if(samples.size()>SportFeatureExtractor.MAX_WINDOWS)throw new IllegalArgumentException("too many samples");
        List<StepInterval> out=new ArrayList<>();
        CounterSample previous=null;
        for(CounterSample s:samples){
            if(s==null||!Double.isFinite(s.seconds)||s.seconds<0||s.count<0||
                previous!=null&&s.seconds<=previous.seconds)throw new IllegalArgumentException("invalid counter sequence");
            if(previous!=null&&s.epoch==previous.epoch&&s.count>=previous.count){
                double dt=s.seconds-previous.seconds;
                long delta=s.count-previous.count;
                if(dt<=MAX_COUNTER_GAP&&delta<=dt*5)out.add(new StepInterval(previous.seconds,s.seconds,delta));
            }
            previous=s;
        }
        return Collections.unmodifiableList(out);
    }
    private static double quantile(List<Rate> sorted,double total,double q){
        double sum=0;for(Rate r:sorted){sum+=r.seconds;if(sum>=total*q)return r.value;}
        return sorted.get(sorted.size()-1).value;
    }
    private static double median(List<Double> v){
        v.sort(Double::compare);int n=v.size();return n%2==0?(v.get(n/2-1)+v.get(n/2))/2:v.get(n/2);
    }
    static void addFeatures(double duration,List<SportFeatureExtractor.Window> windows,SportRecognition.Vector out){
        List<Rate> rates=new ArrayList<>();
        List<Double> activeBouts=new ArrayList<>(),pauseBouts=new ArrayList<>();
        double covered=0,activeTime=0,zeroTime=0,highTime=0,sum=0,sumSquares=0;
        double lastEnd=-1,bout=0,changes=0,changeTime=0;
        Double priorRate=null; Boolean priorActive=null,priorHigh=null; boolean boutObservedStart=false;
        int starts=0,highStarts=0,adjacentPairs=0;
        for(SportFeatureExtractor.Window w:windows){
            double dt=w.endSeconds-w.startSeconds;
            Double count=w.stepDelta;
            boolean valid=count!=null&&Double.isFinite(count)&&count>=0&&count<=dt*5&&dt<=MAX_FINE_WINDOW;
            if(!valid||w.startSeconds>lastEnd+1e-6){
                // Boundary-censored bouts are not included in median bout lengths.
                priorRate=null;priorActive=null;priorHigh=null;bout=0;boutObservedStart=false;
            }
            lastEnd=w.endSeconds;
            if(!valid)continue;
            double rate=count*60/dt;
            boolean active=rate>=ACTIVE_RATE,high=rate>=HIGH_RATE;
            rates.add(new Rate(rate,dt));covered+=dt;sum+=rate*dt;sumSquares+=rate*rate*dt;
            if(active)activeTime+=dt;if(count==0)zeroTime+=dt;if(high)highTime+=dt;
            if(priorActive!=null&&priorActive!=active){
                if(active)starts++;
                if(boutObservedStart)(priorActive?activeBouts:pauseBouts).add(bout);
                bout=0;boutObservedStart=true;
            }
            if(Boolean.FALSE.equals(priorHigh)&&high)highStarts++;
            if(priorRate!=null){changes+=abs(rate-priorRate)*dt;changeTime+=dt;adjacentPairs++;}
            priorRate=rate;priorActive=active;priorHigh=high;bout+=dt;
        }
        if(covered<max(30,.5*duration)||rates.size()<4)return;
        double reliability=min(1,covered/duration);
        rates.sort(Comparator.comparingDouble(Rate::value));
        double mean=sum/covered;
        out.put(STEP_RATE_P10,quantile(rates,covered,.1),reliability);
        out.put(STEP_RATE_P90,quantile(rates,covered,.9),reliability);
        out.put(STEP_RATE_IQR,quantile(rates,covered,.75)-quantile(rates,covered,.25),reliability);
        out.put(STEP_ACTIVE_FRACTION,activeTime/covered,reliability);
        out.put(STEP_ZERO_FRACTION,zeroTime/covered,reliability);
        out.put(STEP_HIGH_RATE_FRACTION,highTime/covered,reliability);
        if(mean>=1)out.put(STEP_RATE_CV,sqrt(max(0,sumSquares/covered-mean*mean))/mean,reliability);
        if(adjacentPairs>=3&&changeTime>=max(15,.4*duration)){
            double adjacencyReliability=min(reliability,changeTime/duration);
            out.put(STEP_STARTS_PER_MIN,starts*60/changeTime,adjacencyReliability);
            out.put(STEP_HIGH_STARTS_PER_MIN,highStarts*60/changeTime,adjacencyReliability);
            out.put(STEP_ADJACENT_RATE_CHANGE,changes/changeTime,adjacencyReliability);
        }
        if(activeBouts.size()>=2)out.put(STEP_ACTIVE_BOUT_MEDIAN_SEC,median(activeBouts),reliability);
        if(pauseBouts.size()>=2)out.put(STEP_PAUSE_BOUT_MEDIAN_SEC,median(pauseBouts),reliability);
    }
}
