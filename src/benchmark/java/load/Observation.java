package load;

import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import com.sun.management.OperatingSystemMXBean;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.apache.tomcat.util.threads.ThreadPoolExecutor;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;

final class Observation implements TransactionExecutionListener {
    private final HikariDataSource pool;
    private final MeterRegistry meters;
    private final ThreadPoolExecutor threads;
    private final Connection db, monitor;
    private long committed, aborted;
    private final OperatingSystemMXBean os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private final ThreadLocal<Long> started = new ThreadLocal<>();
    private final LongAdder transactions = new LongAdder(), elapsed = new LongAdder();
    private final List<Sample> samples = new ArrayList<>();
    private final Timer acquire;
    private long gcCount, gcTime, gets, timeouts, deadlocks;
    private double wait;

    private final boolean diagnose;
    private final java.util.concurrent.ConcurrentMap<String,Long> commits=new java.util.concurrent.ConcurrentHashMap<>();
    private final LongAdder attempts=new LongAdder();
    private final java.util.Map<Double,Double> buckets=new java.util.HashMap<>();

    Observation(ApplicationContext ctx, Connection db, Connection monitor, boolean diagnose) {
        this.diagnose=diagnose;
        this.db = db;
        this.monitor = monitor;
        pool = ctx.getBean(HikariDataSource.class);
        meters = ctx.getBean(MeterRegistry.class);
        var server=(TomcatWebServer)((WebServerApplicationContext)ctx).getWebServer();
        threads=(ThreadPoolExecutor)server.getTomcat().getConnector().getProtocolHandler().getExecutor();
        acquire = meters.get("hikaricp.connections.acquire").timer();
        ctx.getBean(ConfigurableTransactionManager.class).addListener(this);
    }

    @Override public void beforeBegin(TransactionExecution tx) {
        if (tx.getTransactionName().endsWith("OrderCreationTransaction.create")) {
            started.set(System.nanoTime());
            Stages.mark("begin");
            attempts.increment();
        }
    }
    @Override public void beforeCommit(TransactionExecution tx) {
        if(tx.getTransactionName().endsWith("OrderCreationTransaction.create")) Stages.mark("preCommit");
    }
    @Override public void afterCommit(TransactionExecution tx, Throwable failure) {
        Long start = started.get();
        if (start != null && tx.getTransactionName().endsWith("OrderCreationTransaction.create")) {
            if (failure == null) {
                Stages.mark("committed");
                transactions.increment();
                elapsed.add(System.nanoTime()-start);
                if(diagnose) {
                    var attrs=(org.springframework.web.context.request.ServletRequestAttributes)
                            org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes();
                    commits.put(attrs.getRequest().getHeader("Idempotency-Key"),System.currentTimeMillis());
                }
            }
            started.remove();
        }
    }
    @Override public void afterRollback(TransactionExecution tx, Throwable failure) { started.remove(); }

    private long gc(boolean count) {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(b -> count ? b.getCollectionCount() : b.getCollectionTime()).sum();
    }

    private long timeouts() {
        return (long) meters.get("hikaricp.connections.timeout").counter().count();
    }

    void database(java.util.Map<String,Object> out, double span) throws Exception {
        try (var s=monitor.createStatement(); var r=s.executeQuery(
                "SELECT xact_commit,xact_rollback,deadlocks FROM pg_stat_database WHERE datname='order_load_isolated'")) {
            r.next();
            if (out!=null) {
                out.put("db_commits",r.getLong(1)-committed);
                out.put("db_rollbacks",r.getLong(2)-aborted);
                out.put("db_commit_tps",(r.getLong(1)-committed)/span);
                out.put("deadlocks",r.getLong(3)-deadlocks);
            }
            committed=r.getLong(1);
            aborted=r.getLong(2);
            deadlocks=r.getLong(3);
        }
    }

    void reset() throws Exception {
        try (var s=monitor.createStatement()) { s.execute("SELECT pg_stat_statements_reset()"); }
        samples.clear();
        attempts.reset();
        commits.clear();
        buckets.clear();
        if(diagnose) for(var b:acquire.takeSnapshot().histogramCounts()) buckets.put(b.bucket(),b.count());
        transactions.reset();
        elapsed.reset();
        gets=acquire.count();
        wait=acquire.totalTime(TimeUnit.MILLISECONDS);
        timeouts=timeouts();
        database(null,0);
        gcCount=gc(true);
        gcTime=gc(false);
    }

    record Sample(long ms, long cpuNs, long k6Ns, long heap, long nonHeap, int busy, int threads,
                  int active, int idle, int pending, int sessions, int executing, int waiting, int blocked,
                  int stockWait, long freeMb, double hostCpu) {}

    void sample(Process k6) throws Exception {
        var p=pool.getHikariPoolMXBean();
        var memory=ManagementFactory.getMemoryMXBean();
        try (var s=monitor.createStatement(); var r=s.executeQuery("""
                SELECT count(*),count(*) FILTER(WHERE state='active'),
                  count(*) FILTER(WHERE wait_event_type='Lock'),
                  count(*) FILTER(WHERE wait_event_type='Lock' AND cardinality(pg_blocking_pids(pid))>0),
                  count(*) FILTER(WHERE wait_event_type='Lock' AND query ILIKE '%from inventory%for update%')
                FROM pg_stat_activity WHERE datname='order_load_isolated' AND application_name='order-http'
                """)) {
            r.next();
            samples.add(new Sample(System.currentTimeMillis(), os.getProcessCpuTime(),
                    k6.info().totalCpuDuration().orElse(Duration.ZERO).toNanos(),
                    memory.getHeapMemoryUsage().getUsed()/1048576, memory.getNonHeapMemoryUsage().getUsed()/1048576,
                    threads.getActiveCount(),threads.getMaximumPoolSize(),
                    p.getActiveConnections(),p.getIdleConnections(),p.getThreadsAwaitingConnection(),
                    r.getInt(1),r.getInt(2),r.getInt(3),r.getInt(4),r.getInt(5),os.getFreeMemorySize()/1048576,
                    diagnose ? os.getCpuLoad()*100 : -1));
        }
        if (samples.getLast().freeMb < 400) throw new IllegalStateException("Host memory safety stop");
    }

    void window(java.nio.file.Path log,String prefix,Audit audit,java.util.Map<String,Object> out,int vus) throws Exception {
        if(commits.size()!=(int)out.get("orders")) throw new IllegalStateException("Commit observations missing");
        Window.measure(log,prefix,audit,out,vus,commits);
        out.put("write_attempts",attempts.sum());
        Object p95="";
        for(var b:acquire.takeSnapshot().histogramCounts()) {
            if(b.count()-buckets.getOrDefault(b.bucket(),0d)>=0.95*(acquire.count()-gets)) {
                p95=b.bucket()/1e6;
                break;
            }
        }
        out.put("acquire_p95_bound_ms",p95);
    }

    void finish(String id, long first, long end, PrintWriter trace, PrintWriter sql, java.util.Map<String,Object> out)
            throws Exception {
        var window=samples.stream().filter(s -> s.ms>=first && s.ms<=end && s.k6Ns>0).toList();
        if (window.size()<2) throw new IllegalStateException("No sampling window");
        for (var s:window) {
            trace.println(id+","+(s.ms-first)+","+s.heap+","+s.nonHeap+","+s.busy+","+s.active+","+s.idle+","
                    +s.pending+","+s.sessions+","+s.executing+","+s.waiting+","+s.blocked+","+s.stockWait+","+s.freeMb);
        }
        var a=window.getFirst();
        var b=window.getLast();
        double nsPerPercent=(b.ms-a.ms)*10000d*os.getAvailableProcessors();
        out.put("samples",window.size());
        if(diagnose) out.put("host_cpu_pct",window.stream().mapToDouble(Sample::hostCpu)
                .filter(v -> v>=0).average().orElse(-1));
        out.put("app_cpu_pct",(b.cpuNs-a.cpuNs)/nsPerPercent);
        out.put("k6_cpu_pct",(b.k6Ns-a.k6Ns)/nsPerPercent);
        out.put("heap_peak_mb",window.stream().mapToLong(Sample::heap).max().orElseThrow());
        out.put("nonheap_peak_mb",window.stream().mapToLong(Sample::nonHeap).max().orElseThrow());
        out.put("gc_count",gc(true)-gcCount);
        out.put("gc_ms",gc(false)-gcTime);
        out.put("busy_peak",window.stream().mapToInt(Sample::busy).max().orElseThrow());
        out.put("tomcat_max",a.threads);
        out.put("pool_max",pool.getMaximumPoolSize());
        out.put("active_peak",window.stream().mapToInt(Sample::active).max().orElseThrow());
        out.put("idle_mean",window.stream().mapToInt(Sample::idle).average().orElseThrow());
        out.put("pending_peak",window.stream().mapToInt(Sample::pending).max().orElseThrow());
        out.put("pending_mean",window.stream().mapToInt(Sample::pending).average().orElseThrow());
        out.put("acquires",acquire.count()-gets);
        out.put("acquire_ms",(acquire.totalTime(TimeUnit.MILLISECONDS)-wait)/(acquire.count()-gets));
        out.put("pool_timeouts",timeouts()-timeouts);
        out.put("db_connections_peak",window.stream().mapToInt(Sample::sessions).max().orElseThrow());
        out.put("db_active_peak",window.stream().mapToInt(Sample::executing).max().orElseThrow());
        out.put("db_lock_peak",window.stream().mapToInt(Sample::waiting).max().orElseThrow());
        out.put("blocked_samples",window.stream().filter(s -> s.blocked>0).count());
        out.put("stock_wait_samples",window.stream().filter(s -> s.stockWait>0).count());
        out.put("write_tx",transactions.sum());
        out.put("write_ms",elapsed.sum()/1e6/transactions.sum());
        try (var s=db.createStatement(); var r=s.executeQuery("""
                SELECT CASE WHEN query ILIKE 'SELECT id FROM inventory%FOR UPDATE%' THEN 'lock'
                            WHEN query ILIKE 'UPDATE inventory%' THEN 'reserve'
                            WHEN query ILIKE 'SELECT i.inventory_id%' THEN 'candidates'
                            END AS op,
                       sum(calls),sum(total_exec_time),max(max_exec_time)
                FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                GROUP BY 1 ORDER BY 1
                """)) {
            while (r.next()) {
                String op=r.getString(1);
                if(op==null) continue;
                sql.println(id+","+op+","+r.getLong(2)+","+r.getDouble(3)/r.getLong(2)+","+r.getDouble(4));
            }
        }
    }
}
