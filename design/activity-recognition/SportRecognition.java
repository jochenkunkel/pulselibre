package de.pulselibre.activities.recognition;

import java.util.*;
import java.io.*;
import java.nio.file.*;
import static java.lang.Math.*;

/**
 * Offline, advisory sport matching. No Android, database, network or sensor dependencies.
 * Inputs must be validated and deduplicated by the caller. Missing features are absent.
 * Scores rank suggestions; they are deliberately NOT probabilities.
 */
public final class SportRecognition {
    private SportRecognition() {}
    public static final int VERSION = 5;
    public static final int MAX_EXAMPLES = 512;
    private static final int MIN_EXAMPLES = 3;

    public enum Feature {
        LOG_DURATION(1.0, .8), SPEED_MEDIAN(4.0, 2), SPEED_P90(6.0, 1),
        SPEED_IQR(3.0, 1), MOVING_FRACTION(.3, 1), STEP_RATE(40, 2),
        STEP_LENGTH(.5, 1), ASCENT_PER_KM(50, 1), HR_ABOVE_REST(30, 1),
        HR_IQR(20, .6), CADENCE(40, 1), RESPIRATION(10, .4),
        STOP_RATE(4, .5), DISTANCE_PER_MINUTE(100, .8),
        ENERGY_PER_MINUTE(5, .4), MOTION_PERIODICITY(.3, 1),
        SPEED_CHANGE(2, .8), HR_CHANGE(15, .6), STEP_RATE_CHANGE(30, .8),
        SPEED_BIN_0(4,0), SPEED_BIN_1(4,0), SPEED_BIN_2(4,0), SPEED_BIN_3(4,0),
        SPEED_BIN_4(4,0), SPEED_BIN_5(4,0), SPEED_BIN_6(4,0), SPEED_BIN_7(4,0),
        HR_BIN_0(30,0), HR_BIN_1(30,0), HR_BIN_2(30,0), HR_BIN_3(30,0),
        HR_BIN_4(30,0), HR_BIN_5(30,0), HR_BIN_6(30,0), HR_BIN_7(30,0),
        STEP_BIN_0(40,0), STEP_BIN_1(40,0), STEP_BIN_2(40,0), STEP_BIN_3(40,0),
        STEP_BIN_4(40,0), STEP_BIN_5(40,0), STEP_BIN_6(40,0), STEP_BIN_7(40,0),
        SPEED_FINE_0(4,0), SPEED_FINE_1(4,0), SPEED_FINE_2(4,0), SPEED_FINE_3(4,0),
        SPEED_FINE_4(4,0), SPEED_FINE_5(4,0), SPEED_FINE_6(4,0), SPEED_FINE_7(4,0),
        SPEED_FINE_8(4,0), SPEED_FINE_9(4,0), SPEED_FINE_10(4,0), SPEED_FINE_11(4,0),
        SPEED_FINE_12(4,0), SPEED_FINE_13(4,0), SPEED_FINE_14(4,0), SPEED_FINE_15(4,0),
        HR_FINE_0(30,0), HR_FINE_1(30,0), HR_FINE_2(30,0), HR_FINE_3(30,0),
        HR_FINE_4(30,0), HR_FINE_5(30,0), HR_FINE_6(30,0), HR_FINE_7(30,0),
        HR_FINE_8(30,0), HR_FINE_9(30,0), HR_FINE_10(30,0), HR_FINE_11(30,0),
        HR_FINE_12(30,0), HR_FINE_13(30,0), HR_FINE_14(30,0), HR_FINE_15(30,0),
        STEP_FINE_0(40,0), STEP_FINE_1(40,0), STEP_FINE_2(40,0), STEP_FINE_3(40,0),
        STEP_FINE_4(40,0), STEP_FINE_5(40,0), STEP_FINE_6(40,0), STEP_FINE_7(40,0),
        STEP_FINE_8(40,0), STEP_FINE_9(40,0), STEP_FINE_10(40,0), STEP_FINE_11(40,0),
        STEP_FINE_12(40,0), STEP_FINE_13(40,0), STEP_FINE_14(40,0), STEP_FINE_15(40,0),
        PHONE_STATIONARY_FRACTION(.35,.8), PHONE_EXTENT_M(200,.8),
        PHONE_PATH_PER_MIN(100,.6), PHONE_PATH_EXTENT_RATIO(8,.5),
        PHONE_TURNS_PER_MIN(3,.5), PHONE_BURSTS_PER_MIN(2,.5),
        PHONE_CARRIED_HINT(1,.7), PHONE_LEFT_HINT(1,.7),
        PHONE_ACTIVE_STATIONARY_FRACTION(.4,.7), PHONE_ACTIVE_MOVING_FRACTION(.4,.7),
        STEP_RATE_P10(40,.5), STEP_RATE_P90(50,.8), STEP_RATE_IQR(40,.7),
        STEP_ACTIVE_FRACTION(.4,.8), STEP_ZERO_FRACTION(.4,.6), STEP_HIGH_RATE_FRACTION(.4,.8),
        STEP_STARTS_PER_MIN(2,.8), STEP_HIGH_STARTS_PER_MIN(2,.8),
        STEP_ACTIVE_BOUT_MEDIAN_SEC(45,.8), STEP_PAUSE_BOUT_MEDIAN_SEC(30,.7),
        STEP_ADJACENT_RATE_CHANGE(50,.8), STEP_RATE_CV(.7,.6);
        final double scale, weight;
        Feature(double scale, double weight) { this.scale = scale; this.weight = weight; }
    }

    /** Validated summary features; no coordinates, names or raw sensor samples. */
    public static final class Vector {
        private final EnumMap<Feature, Double> values = new EnumMap<>(Feature.class);
        private final EnumMap<Feature, Double> coverage = new EnumMap<>(Feature.class);
        public Vector put(Feature feature, double value) {
            return put(feature,value,.8); // legacy/direct inputs: conservative default, not measured coverage
        }
        public Vector put(Feature feature, double value,double reliability) {
            if (!Double.isFinite(value) || value < 0) throw new IllegalArgumentException("invalid feature");
            if(!Double.isFinite(reliability)||reliability<=0||reliability>1)throw new IllegalArgumentException("invalid reliability");
            if ((feature == Feature.MOVING_FRACTION || feature == Feature.MOTION_PERIODICITY ||
                feature==Feature.PHONE_STATIONARY_FRACTION||feature==Feature.PHONE_CARRIED_HINT||
                feature==Feature.PHONE_LEFT_HINT||feature==Feature.PHONE_ACTIVE_STATIONARY_FRACTION||
                feature==Feature.PHONE_ACTIVE_MOVING_FRACTION||feature==Feature.STEP_ACTIVE_FRACTION||
                feature==Feature.STEP_ZERO_FRACTION||feature==Feature.STEP_HIGH_RATE_FRACTION) && value > 1)
                throw new IllegalArgumentException("fraction outside [0,1]");
            values.put(feature, value);
            coverage.put(feature,reliability);
            return this;
        }
        public Double get(Feature feature) { return values.get(feature); }
        public double reliability(Feature feature){return coverage.getOrDefault(feature,0.0);}
        void setReliability(Feature feature,double reliability){if(get(feature)!=null)put(feature,get(feature),Math.min(1,reliability));}
        public int size() { return values.size(); }
        public Vector copy() { Vector c = new Vector(); c.values.putAll(values);c.coverage.putAll(coverage); return c; }
    }

    /** Stable FIT sport IDs; technical codes are never offered as sports. */
    public static final Set<Integer> FIT_IDS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,
        30,31,32,33,34,35,36,37,38,39,40,41,42,43,44,45,46,47,48,49,53,56,58,59,62,63,64,
        65,66,67,68,69,70,71,72,73,74,75,76,77,78,79,80,81,82,83,84,85,86,87,88,254,255)));
    public enum Policy { RULE_AND_LEARN, LEARN_ONLY, EXPLICIT_ONLY, FALLBACK, SPECIAL }
    public static Policy policy(int id) {
        if (id == 254 || id == 255) return Policy.SPECIAL;
        if (id == 0 || !FIT_IDS.contains(id)) return Policy.FALLBACK;
        // No inferred labels for high-ambiguity activities, transport, or sensitive categories.
        if (Arrays.asList(3,18,20,22,23,24,26,28,34,36,45,46,47,53,56,63,79,80,81,82,85).contains(id))
            return Policy.EXPLICIT_ONLY;
        if (Arrays.asList(1,2,11,17).contains(id)) return Policy.RULE_AND_LEARN;
        return Policy.LEARN_ONLY;
    }
    public static boolean selectable(int id) { return FIT_IDS.contains(id) && id != 254 && id != 255; }
    public static boolean learnable(int id) {
        Policy p = policy(id); return p == Policy.RULE_AND_LEARN || p == Policy.LEARN_ONLY;
    }

    /** Count effective classifications for distinct activities, never training examples or suggestions. */
    public static List<Integer> frequentSports(Map<String, Integer> assigned, Comparator<Integer> localizedOrder) {
        Map<Integer, Integer> counts = new HashMap<>();
        for (Integer id : assigned.values()) {
            if (id != null && id != 0 && id != 3 && selectable(id))
                counts.merge(id, 1, Integer::sum);
        }
        List<Integer> ranked = new ArrayList<>(counts.keySet());
        ranked.sort(Comparator.comparingInt((Integer id) -> counts.get(id)).reversed()
            .thenComparing(localizedOrder).thenComparingInt(Integer::intValue));
        return Collections.unmodifiableList(new ArrayList<>(ranked.subList(0, min(5, ranked.size()))));
    }

    public static final class Example {
        public final String key; public final int sport; public final Vector vector;
        public Example(String key, int sport, Vector vector) {
            if (key == null || key.isEmpty() || key.length() > 128 || !learnable(sport) || vector == null)
                throw new IllegalArgumentException("invalid training example");
            this.key = key; this.sport = sport; this.vector = vector.copy();
        }
    }
    public enum Source { MANUAL, FIT, PERSONAL, RULE, UNKNOWN }
    public static final class Candidate {
        public final int sport; public final double score; public final Source source; public final String reason;
        Candidate(int sport, double score, Source source, String reason) {
            this.sport = sport; this.score = score; this.source = source; this.reason = reason;
        }
    }
    public static final class Result {
        public enum Decision { ASSIGNED, SUGGESTED, AMBIGUOUS, UNKNOWN }
        public final Integer assigned; public final Source source; public final List<Candidate> candidates;
        public final Decision decision;
        Result(Integer assigned, Source source, List<Candidate> candidates) {
            this.assigned = assigned; this.source = source;
            this.candidates = Collections.unmodifiableList(new ArrayList<>(candidates));
            this.decision=assigned!=null?Decision.ASSIGNED:candidates.isEmpty()?Decision.UNKNOWN:
                candidates.size()>1&&candidates.get(0).score-candidates.get(1).score<=.08+1e-9?
                    Decision.AMBIGUOUS:Decision.SUGGESTED;
        }
    }

    // Only explicit user confirmations become training examples. Prediction never trains itself.
    public static final class Learner {
        private final LinkedHashMap<String, Example> examples = new LinkedHashMap<>();
        private final LinkedHashMap<String,SportIntelligence.Prepared> prepared=new LinkedHashMap<>(8,.75f,true);
        private void invalidate(){prepared.clear();}
        public synchronized void confirm(String key, int sport, Vector vector) {
            if (key == null || key.isEmpty() || key.length() > 128 || !selectable(sport))
                throw new IllegalArgumentException("invalid key or sport");
            examples.remove(key);
            invalidate();
            if (!learnable(sport) || vector == null || !usable(vector)) return;
            examples.put(key, new Example(key, sport, vector));
            while (examples.size() > MAX_EXAMPLES) {
                Map<Integer,Integer> counts=new HashMap<>();
                for(Example e:examples.values())counts.merge(e.sport,1,Integer::sum);
                int maxCount=Collections.max(counts.values());
                Example victim=null;
                for(Example e:examples.values()){
                    if(counts.get(e.sport)!=maxCount)continue;
                    if(victim==null||SportIntelligence.quality(e.vector)<SportIntelligence.quality(victim.vector)-1e-9)
                        victim=e;
                }
                examples.remove(victim.key);
            }
        }
        public synchronized void remove(String key) { examples.remove(key);invalidate(); }
        public synchronized void clear() { examples.clear();invalidate(); }
        public synchronized List<Example> snapshot() {
            List<Example> out = new ArrayList<>();
            for (Example e : examples.values()) out.add(new Example(e.key, e.sport, e.vector));
            return out;
        }
        public synchronized void restore(List<Example> snapshot) {
            if (snapshot.size() > MAX_EXAMPLES) throw new IllegalArgumentException("too many examples");
            LinkedHashMap<String, Example> next = new LinkedHashMap<>();
            for (Example e : snapshot) {
                if (!usable(e.vector) || next.put(e.key, new Example(e.key, e.sport, e.vector)) != null)
                    throw new IllegalArgumentException("invalid or duplicate example");
            }
            examples.clear(); examples.putAll(next);
            invalidate();
        }
        private synchronized SportIntelligence.Prepared prepare(String key){
            String excluded=examples.containsKey(key)?key:null;
            SportIntelligence.Prepared p=prepared.get(excluded);
            if(p==null){p=new SportIntelligence.Prepared(excluded,snapshot());prepared.put(excluded,p);}
            while(prepared.size()>8)prepared.remove(prepared.keySet().iterator().next());
            return p;
        }
        public Result match(String key, Integer manual, Integer fit, Vector vector) {
            if (manual != null && selectable(manual)) return new Result(manual, Source.MANUAL, Collections.emptyList());
            if (fit != null && selectable(fit) && fit != 0) return new Result(fit, Source.FIT, Collections.emptyList());
            if (vector == null || !usable(vector)) return new Result(null, Source.UNKNOWN, Collections.emptyList());
            return SportIntelligence.rank(vector, prepare(key), rules(vector),SportIntelligence.Mode.HYBRID);
        }
        /** Retained baseline for whole-session evaluation. */
        public Result matchBaseline(String key, Integer manual, Integer fit, Vector vector) {
            if (manual != null && selectable(manual)) return new Result(manual, Source.MANUAL, Collections.emptyList());
            if (fit != null && selectable(fit) && fit != 0) return new Result(fit, Source.FIT, Collections.emptyList());
            if (vector == null || !usable(vector)) return new Result(null, Source.UNKNOWN, Collections.emptyList());
            Map<Integer, Candidate> best = new HashMap<>();
            for (Candidate c : rules(vector)) best.put(c.sport, c);
            Map<Integer, List<Double>> groups = new HashMap<>();
            for (Example e : snapshot()) {
                if (Objects.equals(key, e.key)) continue; // no self-match
                double d = distance(vector, e.vector);
                if (Double.isFinite(d)) groups.computeIfAbsent(e.sport, s -> new ArrayList<>()).add(d);
            }
            for (Map.Entry<Integer, List<Double>> g : groups.entrySet()) {
                List<Double> distances = g.getValue(); Collections.sort(distances);
                if (distances.size() < MIN_EXAMPLES) continue;
                double d = (distances.get(0) + distances.get(1) + distances.get(2)) / 3;
                if (d > .85) continue; // design hypothesis, requires calibration
                double score = .85 / (1 + d);
                Candidate candidate = new Candidate(g.getKey(), score, Source.PERSONAL, "three_confirmed_neighbours");
                Candidate prior = best.get(g.getKey());
                if (prior == null || prior.score < candidate.score) best.put(g.getKey(), candidate);
            }
            List<Candidate> ranked = new ArrayList<>(best.values());
            ranked.sort(Comparator.comparingDouble((Candidate c) -> c.score).reversed().thenComparingInt(c -> c.sport));
            if (ranked.size() > 3) ranked = new ArrayList<>(ranked.subList(0, 3));
            // Suggestions never silently become assignments, even when there is one candidate.
            return new Result(null, ranked.isEmpty() ? Source.UNKNOWN : ranked.get(0).source, ranked);
        }
    }

    private static boolean usable(Vector v) {
        // Duration and heart rate alone are not movement evidence.
        long summaries=Arrays.stream(Feature.values()).filter(f->f.weight>0&&!f.name().startsWith("PHONE_")&&
            f.ordinal()<Feature.STEP_RATE_P10.ordinal()&&v.get(f)!=null).count();
        return summaries >= 3 && SportIntelligence.signalGroups(v)>=2 && (v.get(Feature.SPEED_MEDIAN) != null ||
            v.get(Feature.STEP_RATE) != null || v.get(Feature.CADENCE) != null ||
            v.get(Feature.MOTION_PERIODICITY) != null);
    }
    private static double distance(Vector a, Vector b) {
        double sum = 0, weight = 0; int shared = 0; boolean movement = false;
        int sizeA=0,sizeB=0;
        for (Feature f : Feature.values()) {
            if(f.weight==0||f==Feature.SPEED_CHANGE||f==Feature.HR_CHANGE||f==Feature.STEP_RATE_CHANGE||
                f.name().startsWith("PHONE_")||f.ordinal()>=Feature.STEP_RATE_P10.ordinal()) continue;
            Double x = a.get(f), y = b.get(f);
            if(x!=null) sizeA++; if(y!=null) sizeB++;
            if (x == null || y == null) continue;
            shared++; weight += f.weight;
            double delta = min(3, abs(x-y) / f.scale);
            sum += f.weight * delta * delta;
            if (f == Feature.SPEED_MEDIAN || f == Feature.STEP_RATE || f == Feature.CADENCE ||
                f == Feature.MOTION_PERIODICITY) movement = true;
        }
        if (shared < 3 || !movement || shared * 2 < max(sizeA, sizeB)) return Double.POSITIVE_INFINITY;
        return sqrt(sum / weight);
    }
    private static List<Candidate> rules(Vector v) {
        List<Candidate> out = new ArrayList<>();
        Double speed = v.get(Feature.SPEED_MEDIAN), steps = v.get(Feature.STEP_RATE);
        Double ascent = v.get(Feature.ASCENT_PER_KM);
        Double cadence = v.get(Feature.CADENCE);
        // Deliberately overlapping hypotheses; no fixed confidence/probability claims.
        // Units: speed m/s, step rate steps/min, ascent m/km, cadence rpm.
        if(v.reliability(Feature.SPEED_MEDIAN)<.5)speed=null;
        if(v.reliability(Feature.STEP_RATE)<.5)steps=null;
        if(v.reliability(Feature.CADENCE)<.5)cadence=null;
        if(v.reliability(Feature.ASCENT_PER_KM)<.5)ascent=null;
        if (speed != null && steps != null && steps >= 45 && steps <= 150 && speed >= .4 && speed <= 2.3) {
            out.add(new Candidate(11,.60,Source.RULE,"walking_speed_and_steps"));
            if (ascent != null && ascent >= 45)
                out.add(new Candidate(17,.65,Source.RULE,"walking_with_ascent"));
        }
        if (speed != null && steps != null && speed >= 1.5 && speed <= 7 && steps >= 125)
            out.add(new Candidate(1,.60,Source.RULE,"running_speed_and_steps"));
        if (speed != null && steps != null && cadence != null && speed >= 2.5 && steps <= 25 && cadence >= 30)
            out.add(new Candidate(2,.60,Source.RULE,"cycling_speed_and_cadence"));
        // No ascent-per-km rule for stair climbing: that needs independent vertical movement evidence.
        // Stationary HR alone never implies cycling or fitness training.
        return out;
    }

    /** Versioned bounded local persistence. Caller supplies an app-private path and serializes IO. */
    public static void save(Path file, Learner learner) throws IOException {
        Path parent = file.toAbsolutePath().getParent(); Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, "sport-model-", ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                out.writeInt(0x504C5352); out.writeInt(VERSION);
                List<Example> examples = learner.snapshot(); out.writeInt(examples.size());
                for (Example e : examples) {
                    out.writeUTF(e.key); out.writeInt(e.sport); out.writeInt(e.vector.size());
                    for (Feature f : Feature.values()) {
                        Double value = e.vector.get(f);
                        if (value != null) { out.writeUTF(f.name()); out.writeDouble(value);out.writeDouble(e.vector.reliability(f)); }
                    }
                }
            }
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
    public static void load(Path file, Learner learner) throws IOException {
        if (Files.size(file) > 4*1024*1024) throw new IOException("model too large");
        List<Example> next = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != 0x504C5352) throw new IOException("unknown model format");
            int version=in.readInt();
            if(version<1||version>VERSION) throw new IOException("unknown model version");
            int n = in.readInt(); if (n < 0 || n > MAX_EXAMPLES) throw new IOException("example count");
            Set<String> seen=new HashSet<>();
            for (int i=0; i<n; i++) {
                String key = in.readUTF(); int sport = in.readInt(); int count = in.readInt();
                if(!seen.add(key))throw new IOException("duplicate activity");
                if (count < 0 || count > Feature.values().length) throw new IOException("feature count");
                Vector v = new Vector();
                for (int j=0; j<count; j++) {
                    Feature f = Feature.valueOf(in.readUTF());
                    if (v.get(f) != null) throw new IOException("duplicate feature");
                    double value=in.readDouble();
                    if(version>=3)v.put(f,value,in.readDouble());else v.put(f,value);
                }
                // V1/V2 low-evidence training entries are not promoted to V3.
                Example example=new Example(key,sport,v);
                if(usable(v))next.add(example);
                else if(version>=3)throw new IOException("insufficient saved evidence");
            }
            if (in.read() != -1) throw new IOException("unexpected trailing data");
            learner.restore(next);
        } catch (IllegalArgumentException e) { throw new IOException("invalid model", e); }
    }
}
