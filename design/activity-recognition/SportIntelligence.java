package de.pulselibre.activities.recognition;

import java.util.*;
import de.pulselibre.activities.recognition.SportRecognition.Vector;
import static java.lang.Math.*;
import static de.pulselibre.activities.recognition.SportRecognition.*;
import static de.pulselibre.activities.recognition.SportRecognition.Feature.*;

/** V2: masked adaptive nearest neighbours, bounded temporal DTW and small randomized tree ensemble.
 * All outputs advisory; the ensemble cannot introduce a candidate without neighbourhood evidence.
 */
public final class SportIntelligence {
    private SportIntelligence() {}
    public enum Family { FOOT, WHEEL, STATIONARY, WATER, SNOW, FIELD, OTHER }
    public static Family family(int id) {
        return switch(id) {
            case 1,11,16,17,35,48,87 -> Family.FOOT;
            case 2,21,30,65,66 -> Family.WHEEL;
            case 4,10,59,62,67,83,84,86 -> Family.STATIONARY;
            case 5,15,19,37,38,39,40,41,42,43,44,76,77,78,88 -> Family.WATER;
            case 12,13,14,33,58 -> Family.SNOW;
            case 6,7,8,9,25,49,64,69,70,71,72,73,74,75 -> Family.FIELD;
            default -> Family.OTHER;
        };
    }
    private static final Feature[] SUMMARY=Arrays.stream(Feature.values()).filter(f->f.weight>0).toArray(Feature[]::new);
    private static boolean motion(Feature f) {return f==SPEED_MEDIAN||f==STEP_RATE||f==CADENCE||f==MOTION_PERIODICITY;}
    private static boolean stepPattern(Feature f){
        return f.ordinal()>=STEP_RATE_P10.ordinal()&&f.ordinal()<=STEP_RATE_CV.ordinal();
    }
    enum Signal { GPS, MOVEMENT, CARDIO, CONTEXT }
    static Signal signal(Feature f){
        return switch(f){
            case LOG_DURATION,STEP_LENGTH,ENERGY_PER_MINUTE -> Signal.CONTEXT;
            case STEP_RATE,CADENCE,MOTION_PERIODICITY,STEP_RATE_CHANGE -> Signal.MOVEMENT;
            case HR_ABOVE_REST,HR_IQR,RESPIRATION,HR_CHANGE -> Signal.CARDIO;
            default -> f.name().startsWith("PHONE_")?Signal.CONTEXT:f.name().startsWith("HR_")?Signal.CARDIO:
                f.name().startsWith("STEP_")?Signal.MOVEMENT:Signal.GPS;
        };
    }
    static int signalGroups(Vector v){
        EnumSet<Signal> groups=EnumSet.noneOf(Signal.class);
        for(Feature f:SUMMARY)if(v.get(f)!=null&&v.reliability(f)>=.5&&signal(f)!=Signal.CONTEXT)groups.add(signal(f));
        return groups.size();
    }
    static double quality(Vector v){
        EnumMap<Signal,Double> best=new EnumMap<>(Signal.class);
        for(Feature f:SUMMARY)if(v.get(f)!=null&&signal(f)!=Signal.CONTEXT)
            best.merge(signal(f),v.reliability(f),Math::max);
        return best.values().stream().mapToDouble(x->x).sum()/3;
    }
    private static double variance(List<Double> xs) {
        double mean=xs.stream().mapToDouble(x->x).average().orElse(0);
        return xs.stream().mapToDouble(x->pow(x-mean,2)).average().orElse(0);
    }
    // Shrink class-specific relevance toward prior weights; sparse classes cannot dominate.
    static EnumMap<Feature,Double> weights(List<Example> same,List<Example> other) {
        EnumMap<Feature,Double> out=new EnumMap<>(Feature.class);
        for(Feature f:SUMMARY){
            List<Double> a=new ArrayList<>(),b=new ArrayList<>();
            for(Example e:same)if(e.vector.get(f)!=null&&e.vector.reliability(f)>=.7)a.add(e.vector.get(f)/f.scale);
            // Equal contribution per competing sport, so frequent walking cannot dominate relevance.
            Map<Integer,List<Double>> competing=new TreeMap<>();
            for(Example e:other)if(e.vector.get(f)!=null&&e.vector.reliability(f)>=.7)
                competing.computeIfAbsent(e.sport,k->new ArrayList<>()).add(e.vector.get(f)/f.scale);
            for(List<Double> values:competing.values())if(values.size()>=6){
                double mean=values.stream().mapToDouble(x->x).average().orElse(0);
                for(int i=0;i<6;i++)b.add(mean);
            }
            double factor=1;
            if(a.size()>=6&&b.size()>=6){
                double gap=abs(a.stream().mapToDouble(x->x).average().orElse(0)-b.stream().mapToDouble(x->x).average().orElse(0));
                double relevance=gap/(.5+sqrt(variance(a))+sqrt(variance(b)));
                factor=.75+.5*min(1.5,relevance);
            }
            out.put(f,f.weight*factor);
        }
        return out;
    }
    static double summaryDistance(Vector a,Vector b,Map<Feature,Double> weights) {
        EnumMap<Signal,Double> sums=new EnumMap<>(Signal.class),weightsByGroup=new EnumMap<>(Signal.class),
            groupCoverage=new EnumMap<>(Signal.class);
        EnumSet<Signal> sharedGroups=EnumSet.noneOf(Signal.class);
        int shared=0,na=0,nb=0; boolean movement=false;
        for(Feature f:SUMMARY){
            Double x=a.get(f),y=b.get(f);
            // Optional V2.3 step dynamics do not invalidate otherwise comparable legacy examples.
            boolean core=!f.name().startsWith("PHONE_")&&!stepPattern(f);
            if(core&&x!=null)na++;if(core&&y!=null)nb++;
            if(x==null||y==null)continue;
            double reliability=min(a.reliability(f),b.reliability(f));
            if(reliability<.5)continue;
            // The twelve derived step features share a modest weight budget inside the movement group.
            double w=weights.getOrDefault(f,f.weight)*reliability*(stepPattern(f)?.4:1),delta=min(3,abs(x-y)/f.scale);
            Signal g=signal(f);
            sums.merge(g,w*delta*delta,Double::sum);weightsByGroup.merge(g,w,Double::sum);
            groupCoverage.merge(g,reliability,Math::max);
            if(g!=Signal.CONTEXT)sharedGroups.add(g);
            if(core)shared++;movement|=motion(f);
        }
        if(shared<3||sharedGroups.size()<2||!movement||shared*2<max(na,nb))return Double.POSITIVE_INFINITY;
        double sum=0,weight=0;
        for(Signal g:sums.keySet()){
            double groupWeight=(g==Signal.CONTEXT?.35:1)*groupCoverage.get(g);
            sum+=groupWeight*sums.get(g)/weightsByGroup.get(g);weight+=groupWeight;
        }
        return sqrt(sum/weight);
    }
    /** DTW with at most one bin of warp. No bridging gaps: only complete channels compare. */
    static double temporalDistance(Vector a,Vector b) {
        double total=0;int channels=0;
        for(String channel:List.of("SPEED","HR","STEP")){
            double channelSum=0,channelWeight=0;
            for(int n:new int[]{8,16}){
            String prefix=channel+(n==8?"_BIN_":"_FINE_");
            double[] x=new double[n],y=new double[n];boolean complete=true;
            for(int i=0;i<n;i++){
                Feature f=Feature.valueOf(prefix+i);
                Double v=a.get(f),w=b.get(f);
                if(v==null||w==null||min(a.reliability(f),b.reliability(f))<.6){complete=false;break;}
                x[i]=v/f.scale;y[i]=w/f.scale;
            }
            if(!complete)continue;
            double[][] dp=new double[n+1][n+1];for(double[] row:dp)Arrays.fill(row,Double.POSITIVE_INFINITY);
            dp[0][0]=0;
            int warp=n/8;
            for(int i=1;i<=n;i++)for(int j=max(1,i-warp);j<=min(n,i+warp);j++){
                double cost=min(3,abs(x[i-1]-y[j-1]));
                dp[i][j]=cost*cost+min(dp[i-1][j-1],min(dp[i-1][j]+.05,dp[i][j-1]+.05));
            }
            double w=n==8?.4:.6;
            channelSum+=w*sqrt(dp[n][n]/n);channelWeight+=w;
            }
            if(channelWeight>0){total+=channelSum/channelWeight;channels++;}
        }
        return channels==0?Double.NaN:total/channels;
    }
    static double combinedDistance(Vector a,Vector b,Map<Feature,Double> weights,boolean temporal) {
        double d=summaryDistance(a,b,weights);
        if(!Double.isFinite(d)||d>1.1)return Double.POSITIVE_INFINITY;
        if(!temporal)return d;
        double t=temporalDistance(a,b);
        return Double.isFinite(t)?.72*d+.28*t:d;
    }
    private static Map<Integer,List<Example>> groups(String key,List<Example> examples){
        Map<Integer,List<Example>> groups=new TreeMap<>();
        for(Example e:examples)if(!Objects.equals(key,e.key)&&learnable(e.sport))groups.computeIfAbsent(e.sport,k->new ArrayList<>()).add(e);
        return groups;
    }
    private static final class Node {
        final Feature f;final double cut;final Node left,right;final int label;
        Node(int label){this(null,0,null,null,label);}
        Node(Feature f,double cut,Node left,Node right,int label){this.f=f;this.cut=cut;this.left=left;this.right=right;this.label=label;}
        int predict(Vector v){if(f==null)return label;Double x=v.get(f);return x==null?-1:(x<=cut?left:right).predict(v);}
    }
    private static double impurity(List<Example> rows){
        if(rows.isEmpty())return 0;Map<Integer,Integer> counts=new HashMap<>();
        for(Example e:rows)counts.merge(e.sport,1,Integer::sum);
        double g=1;for(int n:counts.values())g-=pow((double)n/rows.size(),2);return g;
    }
    private static int majority(List<Example> rows){
        Map<Integer,Integer> counts=new TreeMap<>();for(Example e:rows)counts.merge(e.sport,1,Integer::sum);
        int label=-1,best=-1;for(var x:counts.entrySet())if(x.getValue()>best){best=x.getValue();label=x.getKey();}return label;
    }
    private static Node tree(List<Example> rows,Vector query,int depth,Random rng){
        int label=majority(rows);
        if(depth==0||rows.size()<6||impurity(rows)<1e-9)return new Node(label);
        List<Feature> features=new ArrayList<>();
        for(Feature f:SUMMARY)if(signal(f)!=Signal.CONTEXT&&query.get(f)!=null&&query.reliability(f)>=.7&&
            rows.stream().allMatch(e->e.vector.get(f)!=null&&e.vector.reliability(f)>=.7))features.add(f);
        Collections.shuffle(features,rng);Feature best=null;double cut=0,gain=.015;
        List<Example> bestL=null,bestR=null;double initial=impurity(rows);
        for(Feature f:features.subList(0,min(5,features.size()))){
            double[] values=rows.stream().mapToDouble(e->e.vector.get(f)).sorted().toArray();
            for(int q=1;q<=3;q++){
                double t=values[(values.length-1)*q/4];List<Example> left=new ArrayList<>(),right=new ArrayList<>();
                for(Example e:rows)(e.vector.get(f)<=t?left:right).add(e);
                if(left.size()<2||right.size()<2)continue;
                double score=initial-(left.size()*impurity(left)+right.size()*impurity(right))/rows.size();
                if(score>gain){gain=score;best=f;cut=t;bestL=left;bestR=right;}
            }
        }
        if(best==null)return new Node(label);
        return new Node(best,cut,tree(bestL,query,depth-1,rng),tree(bestR,query,depth-1,rng),label);
    }
    /** Experimental balanced forest, 12 depth-3 trees; no imputation, no probability interpretation. */
    static List<Node> trainForest(Vector query,Map<Integer,List<Example>> groups){
        List<Integer> ids=new ArrayList<>();
        for(var g:groups.entrySet())if(g.getValue().size()>=6)ids.add(g.getKey());
        if(ids.size()<2)return Collections.emptyList();
        Random rng=new Random(17021);List<Node> trees=new ArrayList<>();
        for(int i=0;i<12;i++){
            List<Example> sample=new ArrayList<>();
            for(int id:ids){List<Example> rows=groups.get(id);for(int j=0;j<6;j++)sample.add(rows.get(rng.nextInt(rows.size())));}
            Node n=tree(sample,query,3,rng);
            if(n.f!=null)trees.add(n);
        }
        return trees;
    }
    static Map<Integer,Double> forest(Vector query,Map<Integer,List<Example>> groups){
        return vote(query,trainForest(query,groups));
    }
    private static Map<Integer,Double> vote(Vector query,List<Node> trees){
        Map<Integer,Double> votes=new TreeMap<>();
        for(Node n:trees){int prediction=n.predict(query);if(prediction>=0)votes.merge(prediction,1.0/12,Double::sum);}
        return votes;
    }
    static final class Prepared{
        final Map<Integer,List<Example>> groups;
        final Map<Integer,EnumMap<Feature,Double>> weights=new TreeMap<>();
        private final LinkedHashMap<Long,List<Node>> forests=new LinkedHashMap<>(8,.75f,true);
        Prepared(String key,List<Example> examples){
            groups=groups(key,examples);
            for(var g:groups.entrySet()){
                List<Example> other=new ArrayList<>();
                for(var h:groups.entrySet())if(!h.getKey().equals(g.getKey()))other.addAll(h.getValue());
                weights.put(g.getKey(),weights(g.getValue(),other));
            }
        }
        synchronized Map<Integer,Double> forest(Vector query){
            long mask=0;for(int i=0;i<SUMMARY.length;i++)if(query.get(SUMMARY[i])!=null&&query.reliability(SUMMARY[i])>=.7)mask|=1L<<i;
            List<Node> trees=forests.get(mask);
            if(trees==null){trees=trainForest(query,groups);forests.put(mask,trees);}
            while(forests.size()>8)forests.remove(forests.keySet().iterator().next());
            return vote(query,trees);
        }
    }
    public enum Mode { ADAPTIVE_NEIGHBOURS, TEMPORAL_NEIGHBOURS, FOREST_EXPERIMENT, HYBRID }
    static Result rank(String key,Vector vector,List<Example> examples,List<Candidate> rules){
        return rank(key,vector,examples,rules,Mode.HYBRID);
    }
    static Result rank(String key,Vector vector,List<Example> examples,List<Candidate> rules,Mode mode){
        return rank(vector,new Prepared(key,examples),rules,mode);
    }
    static Result rank(Vector vector,Prepared prepared,List<Candidate> rules,Mode mode){
        Map<Integer,List<Example>> groups=prepared.groups;
        Map<Integer,Candidate> best=new TreeMap<>();for(Candidate c:rules)best.put(c.sport,c);
        Map<Integer,Double> votes=(mode==Mode.HYBRID||mode==Mode.FOREST_EXPERIMENT)?prepared.forest(vector):Collections.emptyMap();
        for(var g:groups.entrySet()){
            List<Example> same=g.getValue();if(same.size()<3)continue;
            Map<Feature,Double> w=prepared.weights.get(g.getKey());
            List<Example> near=new ArrayList<>();Map<String,Double> ds=new HashMap<>();
            boolean temporal=mode!=Mode.ADAPTIVE_NEIGHBOURS&&mode!=Mode.FOREST_EXPERIMENT;
            for(Example e:same){double d=combinedDistance(vector,e.vector,w,temporal);if(Double.isFinite(d)){
                // Prefer better-covered confirmed examples without excluding lower-quality examples outright.
                ds.put(e.key,d+.12*(1-quality(e.vector)));near.add(e);
            }}
            near.sort(Comparator.comparingDouble(e->ds.get(e.key)));if(near.size()<3)continue;
            // Local subprofile: find a coherent group around a near reference, rather than mixing different styles.
            double d=Double.POSITIVE_INFINITY;
            for(int a=0;a<min(3,near.size());a++){
                Example anchor=near.get(a);double sum=ds.get(anchor.key);int n=1;
                for(Example e:near){if(e==anchor)continue;
                    if(combinedDistance(anchor.vector,e.vector,w,temporal)<=.65){sum+=ds.get(e.key);if(++n==3)break;}
                }if(n==3)d=min(d,sum/3);
            }
            if(d>.85)continue; // out-of-distribution gate precedes any forest vote
            double score=.85/(1+d);
            if(mode==Mode.FOREST_EXPERIMENT){if(!votes.containsKey(g.getKey()))continue;score=.5+.3*votes.get(g.getKey());}
            if(mode==Mode.HYBRID)score=min(.95,score+.08*votes.getOrDefault(g.getKey(),0.0));
            // Soft family evidence from rules; never exclude other families or turn them into labels.
            if(rules.stream().anyMatch(c->family(c.sport)==family(g.getKey())))score=min(.95,score+.025);
            // Phone context may reorder supported candidates, never introduce a sport.
            if(mode==Mode.HYBRID)score=min(.95,score+PhoneGpsContext.compatibility(g.getKey(),vector)
                +BandStepPatterns.compatibility(g.getKey(),vector));
            Candidate c=new Candidate(g.getKey(),score,Source.PERSONAL,"adaptive_personal_"+mode.name().toLowerCase(Locale.ROOT));
            Candidate previous=best.get(c.sport);if(previous==null||previous.score<c.score)best.put(c.sport,c);
        }
        List<Candidate> ranked=new ArrayList<>(best.values());
        ranked.sort(Comparator.comparingDouble((Candidate c)->c.score).reversed().thenComparingInt(c->c.sport));
        if(ranked.size()>3)ranked=new ArrayList<>(ranked.subList(0,3));
        return new Result(null,ranked.isEmpty()?Source.UNKNOWN:ranked.get(0).source,ranked);
    }
}
