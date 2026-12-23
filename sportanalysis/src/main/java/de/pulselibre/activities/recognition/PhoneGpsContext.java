package de.pulselibre.activities.recognition;

import java.util.*;
import static java.lang.Math.*;
import static de.pulselibre.activities.recognition.SportRecognition.Feature.*;

/** Phone trajectory is NOT wearer trajectory. No coordinates are retained in the resulting vector. */
public final class PhoneGpsContext {
    private PhoneGpsContext(){}
    public enum Placement { UNKNOWN, CARRIED, LEFT_ASIDE }
    public enum Observed { UNAVAILABLE, STATIONARY, CONFINED, MOBILE, UNCERTAIN }
    public enum Expectation { USUALLY_CARRIED, OFTEN_LEFT_ASIDE, STATIONARY_OR_LEFT, VARIABLE, SPECIAL }
    public record Fix(double seconds,double latitude,double longitude,double accuracyMeters) {}
    public record Analysis(Observed observed,Placement placement,double coverage,int validSegments,
                           Double extentMeters,Double conservativePathMeters,
                           Double stationaryFraction,Double turnsPerMinute,Double burstsPerMinute) {}
    private record XY(double seconds,double x,double y,double accuracy){}
    private record Segment(XY start,XY end,double lowerDistance,double rawDistance){}
    private static final int MAX_FIXES=20_000;
    private static final double EARTH=6_371_000;
    /** Expectations are soft product hypotheses for every FIT ID, not automatic classifications. */
    public static Expectation expectation(int id){
        if(!SportRecognition.selectable(id)||id==0||id==3||id==18)return Expectation.SPECIAL;
        return switch(id){
            case 1,2,11,12,13,14,16,17,21,25,30,35,48,65,66,69,87 -> Expectation.USUALLY_CARRIED;
            case 5,6,7,8,9,31,33,47,49,64,70,71,72,73,74,75,79,80 -> Expectation.OFTEN_LEFT_ASIDE;
            case 4,10,59,62,63,67,83,84,85,86 -> Expectation.STATIONARY_OR_LEFT;
            default -> Expectation.VARIABLE;
        };
    }
    private static boolean valid(Fix f,double duration){
        return f!=null&&Double.isFinite(f.seconds)&&f.seconds>=0&&f.seconds<=duration&&
            Double.isFinite(f.latitude)&&abs(f.latitude)<=90&&Double.isFinite(f.longitude)&&abs(f.longitude)<=180&&
            Double.isFinite(f.accuracyMeters)&&f.accuracyMeters>0&&f.accuracyMeters<=15;
    }
    private static double wrap(double degrees){return ((degrees+540)%360)-180;}
    private static double quantile(List<Double> a,double q){
        a.sort(Double::compare);return a.get((int)floor((a.size()-1)*q));
    }
    private static Analysis unavailable(Placement p){return new Analysis(Observed.UNAVAILABLE,p,0,0,null,null,null,null,null);}
    private static final class Track {
        final Analysis analysis;final List<Segment> segments;
        Track(Analysis a,List<Segment>s){analysis=a;segments=s;}
    }
    private static Track evaluate(double duration,List<Fix> fixes,Placement p){
        Objects.requireNonNull(p);Objects.requireNonNull(fixes);
        if(!Double.isFinite(duration)||duration<=0||fixes.size()>MAX_FIXES)throw new IllegalArgumentException("invalid session");
        List<Segment> segments=new ArrayList<>();List<XY> points=new ArrayList<>();
        Fix origin=null;XY previous=null;double last=-1;double covered=0,stationary=0,path=0;int turns=0,bursts=0;
        Double lastHeading=null;boolean wasBurst=false;double fineTime=0;
        for(Fix fix:fixes){
            if(fix==null||!Double.isFinite(fix.seconds)||fix.seconds<=last||fix.seconds<0||fix.seconds>duration)
                throw new IllegalArgumentException("unordered/invalid timestamps");
            last=fix.seconds;
            if(!valid(fix,duration)){previous=null;lastHeading=null;wasBurst=false;continue;}
            if(origin==null)origin=fix;
            double x=toRadians(wrap(fix.longitude-origin.longitude))*EARTH*cos(toRadians(origin.latitude));
            double y=toRadians(fix.latitude-origin.latitude)*EARTH;
            XY current=new XY(fix.seconds,x,y,fix.accuracyMeters);
            if(previous!=null){
                double dt=current.seconds-previous.seconds,dx=current.x-previous.x,dy=current.y-previous.y;
                double raw=hypot(dx,dy),noise=current.accuracy+previous.accuracy;
                // Do not interpolate long gaps or retain impossible jumps. Lower distance is conservative, not a true distance estimate.
                if(dt<=30&&raw<=100*dt+noise){
                    double lower=max(0,raw-noise),speed=lower/dt;
                    covered+=dt;path+=lower;
                    if(raw<=noise+max(2,.25*dt))stationary+=dt;
                    segments.add(new Segment(previous,current,lower,raw));
                    points.add(previous);points.add(current);
                    boolean fine=dt<=5&&current.accuracy<=5&&previous.accuracy<=5;
                    if(fine){fineTime+=dt;
                        if(lower>=2){
                            double heading=atan2(dy,dx);
                            if(lastHeading!=null&&abs(atan2(sin(heading-lastHeading),cos(heading-lastHeading)))>=PI/3)turns++;
                            lastHeading=heading;
                        }else lastHeading=null;
                        boolean burst=speed>=4;
                        if(burst&&!wasBurst)bursts++;
                        wasBurst=burst;
                    }else{lastHeading=null;wasBurst=false;}
                }else{lastHeading=null;wasBurst=false;}
            }
            previous=current;
        }
        double coverage=min(1,covered/duration);
        if(segments.size()<10||covered<30||coverage<.5)return new Track(unavailable(p),List.of());
        List<Double> xs=new ArrayList<>(),ys=new ArrayList<>(),accuracy=new ArrayList<>();
        for(XY point:points){xs.add(point.x);ys.add(point.y);accuracy.add(point.accuracy);}
        double extent=hypot(quantile(xs,.95)-quantile(xs,.05),quantile(ys,.95)-quantile(ys,.05));
        double typicalAccuracy=quantile(accuracy,.5),stationaryFraction=stationary/covered;
        Observed observed;
        if(stationaryFraction>=.9&&extent<=max(12,3*typicalAccuracy))observed=Observed.STATIONARY;
        else if(path>=max(30,4*typicalAccuracy)&&extent>max(15,3*typicalAccuracy))
            observed=extent<=100?Observed.CONFINED:Observed.MOBILE;
        else observed=Observed.UNCERTAIN;
        // Small court metrics require precision. Phone stationary is not a proof of person stationary.
        Double reliableExtent=typicalAccuracy<=5||extent>=4*typicalAccuracy?extent:null;
        Double turnRate=fineTime>=.5*duration?turns*60/fineTime:null;
        Double burstRate=fineTime>=.5*duration?bursts*60/fineTime:null;
        return new Track(new Analysis(observed,p,coverage,segments.size(),reliableExtent,path,stationaryFraction,turnRate,burstRate),segments);
    }
    public static Analysis analyze(double duration,List<Fix> fixes,Placement placement){
        return evaluate(duration,fixes,placement).analysis;
    }
    /** Input windows contain athlete/band signals only, never unverified phone-derived velocity or distance. */
    public static SportRecognition.Vector extract(double duration,Double restingHr,List<SportFeatureExtractor.Window> athleteWindows,
                                                   List<Fix> fixes,Placement placement){
        SportRecognition.Vector v=SportFeatureExtractor.extract(duration,restingHr,athleteWindows);
        Track t=evaluate(duration,fixes,placement);Analysis a=t.analysis;
        if(placement!=Placement.UNKNOWN){
            v.put(PHONE_CARRIED_HINT,placement==Placement.CARRIED?1:0,1);
            v.put(PHONE_LEFT_HINT,placement==Placement.LEFT_ASIDE?1:0,1);
        }
        if(a.observed==Observed.UNAVAILABLE)return v;
        v.put(PHONE_STATIONARY_FRACTION,a.stationaryFraction,a.coverage);
        if(a.extentMeters!=null)v.put(PHONE_EXTENT_M,a.extentMeters,a.coverage);
        // Path derived from a conservative noise subtraction, NOT an athlete distance.
        v.put(PHONE_PATH_PER_MIN,a.conservativePathMeters*60/(duration*a.coverage),a.coverage);
        if(a.extentMeters!=null&&a.extentMeters>=15)
            v.put(PHONE_PATH_EXTENT_RATIO,a.conservativePathMeters/a.extentMeters,a.coverage);
        if(a.turnsPerMinute!=null)v.put(PHONE_TURNS_PER_MIN,a.turnsPerMinute,a.coverage);
        if(a.burstsPerMinute!=null)v.put(PHONE_BURSTS_PER_MIN,a.burstsPerMinute,a.coverage);
        // Align band activity intervals and location segments; this is association, not proof of carrying/placement.
        double activeCovered=0, stationaryActive=0,movingActive=0;
        int idx=0;
        for(Segment s:t.segments){
            while(idx<athleteWindows.size()&&athleteWindows.get(idx).endSeconds<=s.start.seconds)idx++;
            for(int i=idx;i<athleteWindows.size();i++){
                SportFeatureExtractor.Window w=athleteWindows.get(i);
                if(w.startSeconds>=s.end.seconds)break;
                double dt=w.endSeconds-w.startSeconds;
                if(dt>300)continue;
                boolean active=w.stepDelta!=null&&Double.isFinite(w.stepDelta)&&w.stepDelta>=dt*.5&&w.stepDelta<=dt*5||
                    w.cadenceRpm!=null&&Double.isFinite(w.cadenceRpm)&&w.cadenceRpm>=30&&w.cadenceRpm<=300||
                    w.motionPeriodicity!=null&&Double.isFinite(w.motionPeriodicity)&&w.motionPeriodicity>=.5&&w.motionPeriodicity<=1;
                if(!active)continue;
                double overlap=max(0,min(w.endSeconds,s.end.seconds)-max(w.startSeconds,s.start.seconds));
                double segmentDuration=s.end.seconds-s.start.seconds;
                double noise=s.start.accuracy+s.end.accuracy;
                activeCovered+=overlap;
                if(s.rawDistance<=noise+max(2,.25*segmentDuration))stationaryActive+=overlap;
                if(s.lowerDistance/segmentDuration>=.4)movingActive+=overlap;
            }
        }
        if(activeCovered>=max(30,.25*duration)){
            double coverage=min(1,activeCovered/duration);
            v.put(PHONE_ACTIVE_STATIONARY_FRACTION,min(1,stationaryActive/activeCovered),coverage);
            v.put(PHONE_ACTIVE_MOVING_FRACTION,min(1,movingActive/activeCovered),coverage);
        }
        // Only a trusted explicit carried hint allows trajectory-derived athlete motion. Never override band values.
        if(placement==Placement.CARRIED&&v.get(SPEED_MEDIAN)==null&&
            a.observed!=Observed.UNCERTAIN&&a.observed!=Observed.STATIONARY){
            List<SportFeatureExtractor.Window> gps=new ArrayList<>();
            for(Segment s:t.segments){
                double dt=s.end.seconds-s.start.seconds;
                // Ambiguous displacements are missing, not stationary athlete motion.
                if(s.rawDistance<2*(s.start.accuracy+s.end.accuracy))continue;
                // Conservative speed estimate, avoid deriving distance or step length from noise-corrected points.
                gps.add(new SportFeatureExtractor.Window(s.start.seconds,s.end.seconds,s.lowerDistance/dt,
                    null,null,null,null,null,null,null,null));
            }
            SportRecognition.Vector phone=SportFeatureExtractor.extract(duration,null,gps);
            for(SportRecognition.Feature f:SportRecognition.Feature.values()){
                if((f==SPEED_MEDIAN||f==SPEED_P90||f==SPEED_IQR||f==MOVING_FRACTION||f==STOP_RATE||
                    f==SPEED_CHANGE||f.name().startsWith("SPEED_BIN_")||f.name().startsWith("SPEED_FINE_"))&&
                    v.get(f)==null&&phone.get(f)!=null)
                    v.put(f,phone.get(f),phone.reliability(f)*.8);
            }
        }
        return v;
    }
    static double compatibility(int sport,SportRecognition.Vector vector){
        Double stationary=vector.get(PHONE_STATIONARY_FRACTION),left=vector.get(PHONE_LEFT_HINT);
        Double path=vector.get(PHONE_PATH_PER_MIN);
        Expectation e=expectation(sport);
        if(left!=null&&left==1&&(e==Expectation.OFTEN_LEFT_ASIDE||e==Expectation.STATIONARY_OR_LEFT))return .025;
        if(stationary!=null&&stationary>=.9&&vector.reliability(PHONE_STATIONARY_FRACTION)>=.6&&
            (e==Expectation.OFTEN_LEFT_ASIDE||e==Expectation.STATIONARY_OR_LEFT))return .02;
        if(path!=null&&path>=20&&vector.reliability(PHONE_PATH_PER_MIN)>=.6&&e==Expectation.USUALLY_CARRIED)return .02;
        return 0; // no negative penalty: phone placement varies between people and sessions
    }
}
