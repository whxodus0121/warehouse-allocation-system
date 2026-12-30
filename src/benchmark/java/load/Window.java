package load;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;

final class Window {
    // Count in-flight HTTP calls separately from allocated VUs and full k6 iterations.
    static void measure(Path log, String prefix, Audit audit, Map<String,Object> out, int vus,
                        Map<String,Long> commits) throws Exception {
        long origin=0, last=0, occupied=0;
        int duration=audit.seconds*1000;
        int[] changes=new int[duration+1];
        int full=0;
        int arrivals=0, completed=0, replies=0, late=0;
        double iteration=0;
        var starts=new HashSet<String>();
        var workers=new HashSet<String>();
        for(String line:Files.readAllLines(log)) {
            var c=line.split(",");
            switch(c[0]) {
                case "S" -> {
                    if(!starts.add(prefix+"-"+c[1])) throw new IllegalStateException("Duplicate start");
                    if(origin==0) origin=Long.parseLong(c[2]);
                    if(origin!=Long.parseLong(c[2])) throw new IllegalStateException("Clock mismatch");
                    workers.add(c[3]);
                }
                case "R" -> {
                    int from=Math.toIntExact(Long.parseLong(c[3])-origin);
                    int to=Math.toIntExact(Long.parseLong(c[4])-origin);
                    if(from<0 || to<from) throw new IllegalStateException("Invalid request interval");
                    if(from<duration) {
                        arrivals++;
                        changes[from]++;
                        changes[Math.min(to,duration)]--;
                        occupied+=Math.min(to,duration)-from;
                    }
                    if(to<duration) {
                        completed++;
                        if (c[5].equals("201") && Integer.parseInt(c[8])==audit.width()) full++;
                    }
                    if(Integer.parseInt(c[5])>0) replies++;
                    last=Math.max(last,to);
                }
                case "D" -> iteration=Double.parseDouble(c[3]);
            }
        }
        if(!starts.equals(audit.requests.keySet()) || !starts.containsAll(commits.keySet()) || workers.size()>vus)
            throw new IllegalStateException("Iteration accounting mismatch");
        for(long at:commits.values()) if(at>=origin+duration) late++;
        int running=0,peak=0,checkpoint=0;
        if(prefix.startsWith("trial-")) out.put("window_full",full);
        out.put("vus",vus);
        out.put("used_vus",workers.size());
        for(int i=0;i<duration;i++) {
            running+=changes[i];
            peak=Math.max(peak,running);
            if(i+1==duration*(checkpoint+1)/3) out.put("inflight_"+checkpoint++,running);
        }
        out.put("http_peak",peak);
        out.put("http_mean_active",occupied/(double)duration);
        out.put("iteration_ms",iteration);
        out.put("in_window_starts",arrivals);
        out.put("in_window_completions",completed);
        out.put("window_started_rps",arrivals/(double)audit.seconds);
        out.put("window_completed_rps",completed/(double)audit.seconds);
        out.put("http_responses",replies);
        out.put("unfinished",starts.size()-audit.requests.size());
        out.put("late_completions",starts.size()-completed);
        out.put("late_commits",late);
        out.put("drain_ms",Math.max(0,last-duration));
    }
}
