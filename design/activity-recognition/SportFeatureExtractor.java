package de.pulselibre.activities.recognition;

import java.util.*;
import static de.pulselibre.activities.recognition.SportRecognition.Feature.*;

/**
 * Adapts already quality-filtered, non-overlapping activity windows to the matcher.
 * Window means must represent their entire interval; leave absent fields null.
 * Never infer zero from a missing sensor. No raw locations are stored or consumed.
 */
public final class SportFeatureExtractor {
    private SportFeatureExtractor() {}
    public static final int MAX_WINDOWS = 20_000;

    public static final class Window {
        public final double startSeconds, endSeconds;
        public final Double speedMps, stepDelta, distanceMeters, ascentMeters, heartRate,
            cadenceRpm, breathingRate, energyKcal, motionPeriodicity;
        public Window(double startSeconds, double endSeconds, Double speedMps, Double stepDelta,
                      Double distanceMeters, Double ascentMeters, Double heartRate, Double cadenceRpm,
                      Double breathingRate, Double energyKcal, Double motionPeriodicity) {
            this.startSeconds=startSeconds; this.endSeconds=endSeconds;
            this.speedMps=speedMps; this.stepDelta=stepDelta; this.distanceMeters=distanceMeters;
            this.ascentMeters=ascentMeters; this.heartRate=heartRate; this.cadenceRpm=cadenceRpm;
            this.breathingRate=breathingRate; this.energyKcal=energyKcal; this.motionPeriodicity=motionPeriodicity;
        }
    }
    private static boolean valid(Double value, double max) {
        return value != null && Double.isFinite(value) && value >= 0 && value <= max;
    }
    private static final class Weighted {
        final double value, seconds;
        Weighted(double value, double seconds) { this.value=value; this.seconds=seconds; }
    }
    private static double quantile(List<Weighted> values, double q) {
        values.sort(Comparator.comparingDouble(a -> a.value));
        double total=0; for (Weighted w:values) total+=w.seconds;
        double cumulative=0; for (Weighted w:values) {
            cumulative+=w.seconds; if (cumulative>=total*q) return w.value;
        }
        return values.get(values.size()-1).value;
    }
    public static SportRecognition.Vector extract(double durationSeconds, Double restingHr, List<Window> windows) {
        if (!Double.isFinite(durationSeconds) || durationSeconds <= 0 || windows.size()>MAX_WINDOWS)
            throw new IllegalArgumentException("invalid session");
        SportRecognition.Vector out=new SportRecognition.Vector().put(LOG_DURATION,Math.log1p(durationSeconds/60));
        List<Weighted> speeds=new ArrayList<>(), hrs=new ArrayList<>(), cadences=new ArrayList<>(),
            breaths=new ArrayList<>(), motions=new ArrayList<>();
        double last=0, speedTime=0, movingTime=0, stepTime=0, steps=0, pairedTime=0, pairedSteps=0,
            pairedDistance=0, ascentTime=0, asc=0, ascentDistance=0, hrTime=0, cadenceTime=0,
            breathTime=0, motionTime=0, distance=0, distanceTime=0, energy=0, energyTime=0;
        int stops=0; Boolean previouslyMoving=null;
        for (Window w:windows) {
            if (!Double.isFinite(w.startSeconds)||!Double.isFinite(w.endSeconds)||
                w.startSeconds<last || w.endSeconds<=w.startSeconds || w.endSeconds>durationSeconds)
                throw new IllegalArgumentException("invalid or overlapping window");
            if (w.startSeconds>last) previouslyMoving=null;
            double dt=w.endSeconds-w.startSeconds; last=w.endSeconds;
            // Limit contribution of unreasonably coarse windows, particularly for speed dynamics.
            if (dt>300) { previouslyMoving=null; continue; }
            if (valid(w.speedMps,100)) {
                speeds.add(new Weighted(w.speedMps,dt)); speedTime+=dt;
                boolean moving=w.speedMps>=.4;
                if(moving) movingTime+=dt;
                if(Boolean.TRUE.equals(previouslyMoving)&&!moving) stops++;
                previouslyMoving=moving;
            } else previouslyMoving=null;
            boolean stepValid=valid(w.stepDelta,dt*5), distValid=valid(w.distanceMeters,dt*100);
            if(stepValid){stepTime+=dt;steps+=w.stepDelta;}
            if(distValid){distanceTime+=dt;distance+=w.distanceMeters;}
            if(stepValid&&distValid){pairedTime+=dt;pairedSteps+=w.stepDelta;pairedDistance+=w.distanceMeters;}
            if(distValid&&valid(w.ascentMeters,dt*10)){ascentTime+=dt;asc+=w.ascentMeters;ascentDistance+=w.distanceMeters;}
            if(valid(w.heartRate,240)&&w.heartRate>=1){hrTime+=dt;hrs.add(new Weighted(w.heartRate,dt));}
            if(valid(w.cadenceRpm,300)){cadenceTime+=dt;cadences.add(new Weighted(w.cadenceRpm,dt));}
            if(valid(w.breathingRate,100)&&w.breathingRate>0){breathTime+=dt;breaths.add(new Weighted(w.breathingRate,dt));}
            if(valid(w.motionPeriodicity,1)){motionTime+=dt;motions.add(new Weighted(w.motionPeriodicity,dt));}
            if(valid(w.energyKcal,dt)){energyTime+=dt;energy+=w.energyKcal;}
        }
        double required=Math.max(30,.5*durationSeconds);
        if(speedTime>=required){
            out.put(SPEED_MEDIAN,quantile(speeds,.5)).put(SPEED_P90,quantile(speeds,.9))
                .put(SPEED_IQR,quantile(speeds,.75)-quantile(speeds,.25))
                .put(MOVING_FRACTION,movingTime/speedTime).put(STOP_RATE,stops*3600/speedTime);
        }
        if(stepTime>=required) out.put(STEP_RATE,steps*60/stepTime);
        // Only approximate step length where caller supplied synchronous distance/step pairs.
        if(pairedTime>=required&&pairedSteps>=20&&pairedDistance/pairedSteps<=3)
            out.put(STEP_LENGTH,pairedDistance/pairedSteps);
        if(ascentTime>=required&&ascentDistance>=100) out.put(ASCENT_PER_KM,asc*1000/ascentDistance);
        if(hrTime>=required){
            out.put(HR_IQR,quantile(hrs,.75)-quantile(hrs,.25));
            if(valid(restingHr,240)&&restingHr>=1)
                out.put(HR_ABOVE_REST,Math.max(0,quantile(hrs,.5)-restingHr));
        }
        if(cadenceTime>=required) out.put(CADENCE,quantile(cadences,.5));
        if(breathTime>=required) out.put(RESPIRATION,quantile(breaths,.5));
        if(motionTime>=required) out.put(MOTION_PERIODICITY,quantile(motions,.5));
        if(distanceTime>=required) out.put(DISTANCE_PER_MINUTE,distance*60/distanceTime);
        if(energyTime>=required) out.put(ENERGY_PER_MINUTE,energy*60/energyTime);
        out.setReliability(LOG_DURATION,1);
        for(SportRecognition.Feature f:new SportRecognition.Feature[]{SPEED_MEDIAN,SPEED_P90,SPEED_IQR,MOVING_FRACTION,STOP_RATE})
            out.setReliability(f,speedTime/durationSeconds);
        out.setReliability(STEP_RATE,stepTime/durationSeconds);
        out.setReliability(STEP_LENGTH,pairedTime/durationSeconds);
        out.setReliability(ASCENT_PER_KM,ascentTime/durationSeconds);
        out.setReliability(HR_IQR,hrTime/durationSeconds);out.setReliability(HR_ABOVE_REST,hrTime/durationSeconds);
        out.setReliability(CADENCE,cadenceTime/durationSeconds);out.setReliability(RESPIRATION,breathTime/durationSeconds);
        out.setReliability(MOTION_PERIODICITY,motionTime/durationSeconds);
        out.setReliability(DISTANCE_PER_MINUTE,distanceTime/durationSeconds);
        out.setReliability(ENERGY_PER_MINUTE,energyTime/durationSeconds);
        // Eight and sixteen normalized time bins, separate channel coverage, no filling across gaps.
        // Adjacent-bin change is deliberately not calculated through a missing bin.
        for(int channel=0;channel<3;channel++)for(int count:new int[]{8,16}){
            double[] sum=new double[count], covered=new double[count];
            double binWidth=durationSeconds/count;
            String prefix=(channel==0?"SPEED":channel==1?"HR":"STEP")+(count==8?"_BIN_":"_FINE_");
            for(Window w:windows){
                double dt=w.endSeconds-w.startSeconds;
                if(dt>300 || dt>binWidth*(count==8?2:1)) continue;
                Double value=channel==0?w.speedMps:channel==1?w.heartRate:w.stepDelta;
                if(channel==0&&!valid(value,100)||channel==1&&(!valid(value,240)||value<1)||
                    channel==2&&!valid(value,dt*5)) continue;
                double actual=channel==2?value*60/dt:value;
                for(int b=0;b<count;b++){
                    double overlap=Math.max(0,Math.min(w.endSeconds,(b+1)*binWidth)-Math.max(w.startSeconds,b*binWidth));
                    sum[b]+=actual*overlap;covered[b]+=overlap;
                }
            }
            double changes=0; int pairs=0; Double previous=null;
            for(int b=0;b<count;b++){
                if(covered[b]<binWidth*.6){previous=null;continue;}
                double value=sum[b]/covered[b];
                out.put(SportRecognition.Feature.valueOf(prefix+b),value,Math.min(1,covered[b]/binWidth));
                if(previous!=null){changes+=Math.abs(value-previous);pairs++;}
                previous=value;
            }
            if(count==8&&pairs>=3)out.put(channel==0?SPEED_CHANGE:channel==1?HR_CHANGE:STEP_RATE_CHANGE,changes/pairs,
                Math.min(1,pairs/7.0));
        }
        BandStepPatterns.addFeatures(durationSeconds,windows,out);
        return out;
    }
}
