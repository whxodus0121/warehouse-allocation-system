package com.warehouse.benchmark;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class DatabaseSamples implements AutoCloseable {
    private final Map<String,List<Double>> groups = new LinkedHashMap<>();
    private final BufferedWriter runs;
    private final BufferedWriter summary;
    private final BufferedWriter plans;
    private final BufferedWriter nodes;
    private final ObjectMapper json = new ObjectMapper();
    String index;
    private boolean first = true;

    DatabaseSamples(Path dir) throws IOException {
        Files.createDirectories(dir);
        runs = Files.newBufferedWriter(dir.resolve("runs.csv"));
        summary = Files.newBufferedWriter(dir.resolve("summary.csv"));
        plans = Files.newBufferedWriter(dir.resolve("plans.json"));
        nodes = Files.newBufferedWriter(dir.resolve("nodes.csv"));
        runs.write("indexes,operation,metric,repeat,value\n");
        summary.write("indexes,operation,metric,n,median,mean,min,max,p95,cv_pct\n");
        nodes.write("indexes,operation,path,node,relation,index_name,estimate,actual,loops,removed_filter,shared_hit,shared_read\n");
        plans.write("[");
    }

    void add(String operation, String metric, int repeat, double value) throws IOException {
        if (repeat <= 0) return;
        String key = index + "," + operation + "," + metric;
        groups.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        runs.write(key + "," + repeat + "," + value + "\n");
    }

    void elapsed(String operation, int repeat, long start) throws IOException {
        add(operation, "jdbc_ms", repeat, (System.nanoTime()-start)/1e6);
    }

    void explain(String operation, int repeat, String raw) throws IOException {
        var result = json.readTree(raw).get(0);
        var plan = result.get("Plan");
        add(operation, "planning_ms", repeat, result.get("Planning Time").asDouble());
        add(operation, "execution_ms", repeat, result.get("Execution Time").asDouble());
        add(operation, "shared_hit", repeat, plan.get("Shared Hit Blocks").asDouble());
        add(operation, "shared_read", repeat, plan.get("Shared Read Blocks").asDouble());
        if (repeat == 1) {
            if (!first) plans.write(",\n");
            first = false;
            plans.write("{\"indexes\":\"" + index + "\",\"operation\":\"" + operation + "\",\"explain\":" + raw + "}");
            node(operation, "0", plan);
        }
    }

    private void node(String operation, String path, JsonNode n) throws IOException {
        var line = new StringBuilder(index + "," + operation + "," + path);
        for (String key : List.of("Node Type","Relation Name","Index Name","Plan Rows","Actual Rows",
                "Actual Loops","Rows Removed by Filter","Shared Hit Blocks","Shared Read Blocks")) {
            line.append(',').append(n.has(key) ? n.get(key).asString() : "");
        }
        nodes.write(line + "\n");
        int child = 0;
        for (var branch : n.path("Plans")) node(operation, path + "." + child++, branch);
    }

    void flush() throws IOException {
        for (var entry : groups.entrySet()) {
            var a = entry.getValue().stream().mapToDouble(x -> x).sorted().toArray();
            int n = a.length;
            double mean = java.util.Arrays.stream(a).average().orElseThrow();
            double squares = java.util.Arrays.stream(a).map(x -> (x-mean)*(x-mean)).sum();
            String cv = n < 2 || mean == 0 ? "" : String.format(Locale.ROOT,"%.6f",Math.sqrt(squares/(n-1))/mean*100);
            summary.write(String.format(Locale.ROOT,"%s,%d,%.6f,%.6f,%.6f,%.6f,%.6f,%s%n",entry.getKey(), n,
                    (a[(n-1)/2]+a[n/2])/2,mean,a[0],a[n-1],a[(95*n+99)/100-1],cv));
        }
        groups.clear();
        summary.flush();
        runs.flush();
        nodes.flush();
        plans.flush();
    }

    @Override public void close() throws IOException {
        plans.write("]\n");
        plans.close();
        nodes.close();
        runs.close();
        summary.close();
    }
}
