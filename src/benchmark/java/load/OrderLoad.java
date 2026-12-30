package load;

import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.warehouse.WarehouseApplication;
import com.warehouse.common.WriteSupport;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

public class OrderLoad {
    static final Path SOURCE=Path.of("src/benchmark/java/load");
    static final ZoneId SEOUL=ZoneId.of("Asia/Seoul");
    static final ObjectMapper JSON=new ObjectMapper();
    static final int VUS=32;
    static final LongAdder checks=new LongAdder(), cost=new LongAdder();
    static boolean fast;

    // Explicitly registered only on the benchmark classpath. Both paths verify the supplied secret.
    static class Credentials {
        @Bean @Primary
        PasswordEncoder encoder() { return measuredEncoder(); }
    }

    private static PasswordEncoder measuredEncoder() {
        var bcrypt=new BCryptPasswordEncoder();
        return new PasswordEncoder() {
            public String encode(CharSequence raw) {
                return fast ? WriteSupport.hash(raw.toString()) : bcrypt.encode(raw);
            }
            public boolean matches(CharSequence raw,String encoded) {
                long start=System.nanoTime();
                try {
                    return fast ? encode(raw).equals(encoded) : bcrypt.matches(raw,encoded);
                } finally {
                    checks.increment();
                    cost.add(System.nanoTime()-start);
                }
            }
        };
    }

    private final Path dir;
    private final String k6;
    private final String secret=UUID.randomUUID().toString();
    private final LocalDate day=LocalDate.now(SEOUL).plusDays(1);
    private int port;
    private List<Map<String,Object>> sessions;
    private boolean diagnose;
    private boolean comparison, sessionAuth;
    private LockTrial trial;
    private int loginEvery;
    private SessionCounts counts;
    private int vus=VUS;
    private Observation observer;
    private Statement db;
    private PrintWriter trace, sql, results;
    private boolean header=true;

    private OrderLoad(Path dir, String k6) {
        this.dir=dir;
        this.k6=k6;
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        String plan=args[0];
        if (!List.of("smoke","pilot","main","vu","capacity","pools","control","locks","plain","check","distinct",
                "auth-basic","auth-session","auth-scale","auth-mixed","auth-smoke","trial-smoke","trial-main").contains(plan))
            throw new IllegalArgumentException(plan);
        int resume=plan.equals("trial-main") ? Integer.getInteger("trial.resume",0) : 0;
        if(resume<0 || resume>=90) throw new IllegalArgumentException("Invalid resume offset");
        Path dir=Files.createDirectories(Path.of("build/order-load",resume==0?plan:plan+"-"+resume));
        new OrderLoad(dir,args[1]).run(plan);
    }

    private void run(String plan) throws Exception {
        comparison=plan.startsWith("auth-") || plan.startsWith("trial-");
        sessionAuth=comparison && !plan.equals("auth-basic");
        diagnose=!List.of("smoke","pilot","main").contains(plan);
        boolean detailed=List.of("locks","check","distinct").contains(plan);
        if(detailed)
            Files.writeString(dir.resolve("stages.csv"),"");
        if(diagnose) vus=plan.equals("vu")?200:64;
        try (var pg=new PostgreSQLContainer("postgres:18.7");
             var series=new PrintWriter(Files.newBufferedWriter(dir.resolve("samples.csv")));
             var statements=new PrintWriter(Files.newBufferedWriter(dir.resolve("sql.csv")));
             var rows=new PrintWriter(Files.newBufferedWriter(dir.resolve("runs.csv")))) {
            trace=series;
            sql=statements;
            results=rows;
            trace.println("id,offset_ms,heap_mb,nonheap_mb,busy,active,idle,pending,connections,executing,lock_wait,blocked,stock_wait,free_mb");
            sql.println("id,operation,calls,mean_ms,max_ms");
            pg.withDatabaseName("order_load_isolated").withPassword(UUID.randomUUID().toString());
            pg.withCommand("postgres","-c","shared_preload_libraries=pg_stat_statements");
            pg.withCreateContainerCmdModifier(c -> c.getHostConfig().withPortBindings(
                    new PortBinding(Ports.Binding.bindIp("127.0.0.1"),new ExposedPort(5432))));
            pg.start();
            try (var connection=DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
                 var monitor=DriverManager.getConnection(pg.getJdbcUrl().replace("/order_load_isolated","/postgres"),
                         pg.getUsername(),pg.getPassword());
                 var statement=connection.createStatement()) {
                db=statement;
                try (var admin=monitor.createStatement()) { admin.execute("CREATE EXTENSION pg_stat_statements"); }
                db.execute("CREATE EXTENSION pg_stat_statements");
                try (var r=db.executeQuery("""
                        SELECT current_setting('server_version_num'),current_setting('max_connections'),
                            current_setting('fsync'),current_setting('full_page_writes'),current_setting('synchronous_commit')
                        """)) {
                    r.next();
                    System.out.printf("PostgreSQL %s max_connections=%s durability=%s/%s/%s%n",
                            r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5));
                    if(r.getInt(1)!=180007 || r.getInt(2)<55) throw new IllegalStateException("PostgreSQL limits");
                }
                var pools=switch(plan) {
                    case "main" -> List.of(0,5,20,50);
                    case "pools" -> List.of(20);
                    case "control" -> List.of(0,20);
                    default -> List.of(0);
                };
                for (int pool : pools) {
                    var modes=diagnose ? List.of(detailed || List.of("control","plain").contains(plan))
                            : pool==0 ? List.of(false,true) : List.of(true);
                    for (boolean light : modes) {
                        fast=light;
                        var builder=new SpringApplicationBuilder(WarehouseApplication.class,Credentials.class);
                        if(plan.startsWith("trial-")) builder.sources(LockTrial.class);
                        if(detailed) builder.sources(Stages.class);
                        if(!sessionAuth) builder.sources(BasicBaseline.class);
                        if(comparison) builder.sources(SessionCounts.class);
                        var settings=new java.util.ArrayList<>(List.of(
                                "--spring.profiles.active=local","--server.address=127.0.0.1","--server.port=0",
                                "--server.tomcat.mbeanregistry.enabled=true","--logging.level.root=WARN",
                                "--spring.main.banner-mode=off","--spring.flyway.locations=classpath:db/migration",
                                "--spring.flyway.target=4","--warehouse.expiration.enabled=false",
                                "--warehouse.reallocation.enabled=false","--warehouse.local.customer-password="+secret,
                                "--warehouse.local.operator-password="+UUID.randomUUID(),
                                "--spring.datasource.url="+pg.getJdbcUrl(),"--spring.datasource.username="+pg.getUsername(),
                                "--spring.datasource.password="+pg.getPassword(),
                                "--spring.datasource.hikari.data-source-properties.ApplicationName=order-http"));
                        if(pool>0) settings.add("--spring.datasource.hikari.maximum-pool-size="+pool);
                        if(diagnose) settings.add("--management.metrics.distribution.expiry.hikaricp.connections.acquire=1h");
                        if(diagnose) settings.add("--management.metrics.distribution.slo.hikaricp.connections.acquire="
                                +"10us,50us,100us,250us,500us,1ms,2ms,5ms,10ms,20ms,50ms,100ms,200ms,500ms,1s,2s,5s");
                        try (var app=builder.run(settings.toArray(String[]::new))) {
                            port=app.getEnvironment().getRequiredProperty("local.server.port",Integer.class);
                            int max=app.getBean(HikariDataSource.class).getMaximumPoolSize();
                            if(max!=(pool==0?10:pool)) throw new IllegalStateException("Unexpected pool "+max);
                            if(plan.startsWith("trial-")) trial=app.getBean(LockTrial.class);
                            if(comparison) counts=app.getBean(SessionCounts.class);
                            seed(false);
                            var setup=new SessionSetup(port);
                            sessions=sessionAuth ? setup.login(vus,secret) : credentials();
                            if(sessionAuth && (checks.sum()!=vus || counts.active()!=vus))
                                throw new IllegalStateException("Invalid pre-login count");
                            observer=new Observation(app,connection,monitor,diagnose);
                            System.out.printf("Ready auth=%s pool=%d deadline=%s%n",sessionAuth?"session":fast?"light":"bcrypt",max,day);
                            execute(plan,max);
                            if(sessionAuth) {
                                setup.logout(sessions);
                                if(counts.active()!=0) throw new IllegalStateException("Sessions not released");
                                System.out.printf("Logged out %d users, sessions=%d%n",vus,counts.active());
                            }
                        }
                    }
                }
            }
        }
    }

    private void seed(boolean shortage) throws Exception {
        if (!day.equals(LocalDate.now(SEOUL).plusDays(1))) throw new IllegalStateException("Date rollover");
        db.execute(Files.readString(SOURCE.resolve("fixture.sql")).replace("@day",day.toString())
                .replace("@units",shortage?"4":"100000"));
        if (Audit.number(db,"SELECT count(*) FROM inventory i JOIN warehouse_delivery_regions r USING(warehouse_id)"
                +" WHERE r.region_code='LOAD'")!=500 ||
                Audit.number(db,"SELECT protected_quantity(1,1,NULL)")!=1 ||
                Audit.number(db,"SELECT count(*) FROM flyway_schema_history WHERE version='4' AND success")!=1)
            throw new IllegalStateException("Invalid fixture");
    }

    private List<Map<String,Object>> credentials() throws Exception {
        var users=new java.util.ArrayList<Map<String,Object>>();
        try (var client=HttpClient.newHttpClient()) {
            for(int session=0;session<vus;session++) {
                int i=session%100+1;
                String auth="Basic "+Base64.getEncoder().encodeToString(("customer%03d:".formatted(i)+secret)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/csrf"))
                        .header("Authorization",auth).GET().build();
                var res=client.send(req,HttpResponse.BodyHandlers.ofString());
                if(res.statusCode()!=200) throw new IllegalStateException("CSRF "+res.statusCode());
                var node=JSON.readTree(res.body());
                users.add(Map.of("id",i,"auth",auth,"cookie",res.headers().firstValue("Set-Cookie")
                        .orElseThrow().split(";")[0],"token",node.get("token").asString(),
                        "header",node.get("headerName").asString()));
            }
        }
        return users;
    }

    private void execute(String plan,int pool) throws Exception {
        String group=(fast?"light":"bcrypt")+pool;
        if(trial!=null) {
            runTrials(plan.equals("trial-smoke"));
            return;
        }
        if(comparison) {
            runOne(plan+"-warm","spread",60,8);
            if(plan.equals("auth-smoke")) {
                for(int every : new int[]{0,10,1}) {
                    loginEvery=every;
                    runOne(plan+"-"+every,"spread",10,4);
                }
                return;
            }
            if(plan.equals("auth-mixed")) {
                for(int round=1;round<=3;round++) {
                    for(int i=0;i<3;i++) {
                        int index=(i+round-1)%3;
                        loginEvery=index==2?1:10;
                        int rate=index==1?200:125;
                        runOne((loginEvery==1?"fresh":"mixed")+"-"+rate+"-"+round,"spread",rate,30);
                    }
                }
                return;
            }
            int[] rates=plan.equals("auth-scale")?new int[]{250,300,400,500}:new int[]{60,100,125,150,200};
            for(int round=1;round<=3;round++) {
                for(int i=0;i<rates.length;i++) {
                    int rate=rates[(i+round-1)%rates.length];
                    runOne(plan+"-"+rate+"-"+round,"spread",rate,30);
                }
            }
            return;
        }
        if(diagnose) {
            if(List.of("locks","plain","check","distinct").contains(plan)) {
                var shapes=switch(plan) {
                    case "plain" -> List.of("disjoint");
                    case "distinct" -> List.of("distinct");
                    default -> List.of("disjoint","split","hot","multi");
                };
                boolean quick=plan.equals("check");
                runOne(group+"-warm","disjoint",60,quick?4:8);
                for(int round=1;round<=(quick?1:3);round++) {
                    for(int i=0;i<shapes.size();i++) {
                        String shape=shapes.get((i+round-1)%shapes.size());
                        for(int rate : quick ? new int[]{40} : plan.equals("plain") ? new int[]{250}
                                : round==2 ? new int[]{250,60} : new int[]{60,250})
                            runOne(group+"-"+shape+"-"+rate+"-"+round,shape,rate,quick?3:30);
                    }
                }
                return;
            }
            runOne(group+"-warm","spread",80,8);
            for(int round=1;round<=3;round++) {
                if(plan.equals("vu")) {
                    int[] limits={32,64,128,200};
                    for(int i=0;i<limits.length;i++) {
                        vus=limits[(i+round-1)%limits.length];
                        runOne(group+"-v"+vus+"-150-"+round,"spread",150,30);
                    }
                } else {
                    int[] rates=plan.equals("capacity") ? new int[]{60,90,100,125,200} : new int[]{60,125};
                    for(int i=0;i<rates.length;i++) {
                        int rate=rates[(i+round-1)%rates.length];
                        runOne(group+"-v"+vus+"-"+rate+"-"+round,"spread",rate,30);
                    }
                }
            }
            return;
        }
        runOne(group+"-warm", "spread",fast?40:10,3);
        if(plan.equals("smoke")) {
            runOne(group+"-smoke","spread",5,3);
            runOne(group+"-short","short",12,3);
        } else if(plan.equals("pilot")) {
            for(int rate : fast ? List.of(100,250,500) : List.of(25,50,100,150)) {
                runOne(group+"-p"+rate,"spread",rate,5);
            }
        } else {
            var conditions=!fast ? List.of("spread50","spread100","spread125","spread150","spread200")
                    : pool==10 ? List.of("spread100","spread150","spread250","hot250","multi250","short250","spread500")
                    : List.of("spread500");
            for(int round=1;round<=3;round++) {
                for(int i=0;i<conditions.size();i++) {
                    String scenario=conditions.get((i+round-1)%conditions.size());
                    String shape=scenario.replaceAll("[0-9]","");
                    int rate=Integer.parseInt(scenario.substring(shape.length()));
                    runOne(group+"-"+scenario+"-"+round,shape,rate,6);
                }
            }
        }
    }

    private void runTrials(boolean smoke) throws Exception {
        var shapes=List.of("distinct","hot","disjoint","split","multi","edge","inbound","protected",
                "distinct","hot");
        for(var policy:LockTrial.Policy.values()) {
            trial.reset(policy);
            runOne("trial-"+policy+"-warm","disjoint",50,smoke?4:8);
        }
        int skip=smoke?0:Integer.getInteger("trial.resume",0);
        for(int round=0;round<(smoke?1:3);round++) {
            for(int i=0;i<(smoke?8:shapes.size());i++) {
                String shape=shapes.get(i);
                int rate=smoke?40:i<8?250:60;
                for(int j=0;j<3;j++) {
                    if(skip>0) { skip--; continue; }
                    var policy=LockTrial.Policy.values()[(i+j+round)%3];
                    trial.reset(policy);
                    runOne("trial-"+policy+"-"+shape+"-"+rate+"-"+(round+1),shape,rate,smoke?4:30);
                }
            }
        }
    }

    private void runOne(String id,String shape,int rate,int seconds) throws Exception {
        seed(shape.equals("short"));
        if(trial!=null) TrialData.prepare(db,shape);
        if(shape.equals("split")) db.execute(Files.readString(SOURCE.resolve("split.sql")));
        if(shape.equals("distinct")) db.execute(Files.readString(SOURCE.resolve("distinct.sql")));
        Thread.sleep(1300);
        var log=dir.resolve(id+".log");
        var pb=new ProcessBuilder(k6,"run","--quiet","--no-usage-report","--address=127.0.0.1:0",
                "--log-format=raw",SOURCE.resolve("orders.js").toString());
        pb.redirectErrorStream(true).redirectOutput(log.toFile());
        for(int i=0;i<vus;i+=32) pb.environment().put("ORDER_USERS_"+(i/32),
                JSON.writeValueAsString(sessions.subList(i,Math.min(i+32,vus))));
        if(sessionAuth) pb.environment().put("LOGIN_EVERY",Integer.toString(loginEvery));
        if(loginEvery>0) pb.environment().put("LOGIN_SECRET",secret);
        String prefix=id+"-"+UUID.randomUUID();
        pb.environment().put("ORDER_RUN",JSON.writeValueAsString(Map.of("id",prefix,"shape",shape,"seed",17,
                "port",port,"deadline",day.atTime(20,0).atZone(SEOUL).toInstant().toString(),"rate",rate,"seconds",seconds,
                "diagnose",diagnose,"chunks",(vus+31)/32,"vus",vus)));
        if(comparison) counts.reset();
        observer.reset();
        Stages.reset();
        checks.reset();
        cost.reset();
        Process process=pb.start();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds+18);
        try {
            while(!process.waitFor(200,TimeUnit.MILLISECONDS)) {
                observer.sample(process);
                if(System.nanoTime()>deadline) throw new IllegalStateException("k6 safety cutoff");
            }
            if(process.exitValue()!=0) throw new IllegalStateException("k6 failed: "+id);
        } finally {
            if(process.isAlive()) process.destroyForcibly().waitFor();
        }
        Thread.sleep(1300);
        var out=new LinkedHashMap<String,Object>();
        out.put("id",id);
        out.put("auth",sessionAuth?(loginEvery==0?"session":loginEvery==1?"fresh":"mixed"):fast?"light":"bcrypt");
        out.put("shape",shape);
        out.put("target",rate);
        out.put("seconds",seconds);
        if(trial!=null) out.put("sql_calls",TrialData.calls(db));
        var audit=new Audit(log,db,prefix,shape,rate,seconds);
        observer.database(out,(audit.end-audit.start)/1000d);
        for(int i=0; i<=50; i++) {
            if(Audit.number(db,"SELECT count(*) FROM pg_stat_activity WHERE application_name='order-http' AND state<>'idle'")==0) break;
            if(i==50) throw new IllegalStateException("Server did not drain");
            Thread.sleep(200);
        }
        audit.validate(out);
        if(diagnose) observer.window(log,prefix,audit,out,vus);
        if(diagnose) Stages.report(dir,id,db,audit,out);
        out.put("auth_checks",checks.sum());
        out.put("auth_ms",checks.sum()==0?"":cost.sum()/1e6/checks.sum());
        observer.finish(id,audit.start,audit.end,trace,sql,out);
        if(comparison) {
            long lookups=Audit.number(db,"""
                    SELECT coalesce(sum(calls),0) FROM pg_stat_statements
                    WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                      AND query ILIKE 'select count(% from customers %'
                    """);
            out.put("customer_checks",lookups);
            out.put("sessions_peak",counts.peak());
            out.put("sessions_end",counts.active());
            long logins=sessionAuth ? SessionSetup.flows(log,out,loginEvery,audit.requests.size()) : 0;
            if(lookups!=audit.requests.size()+2*logins || counts.active()!=vus
                    || (sessionAuth && checks.sum()!=logins))
                throw new IllegalStateException("Lookup or session count: "+lookups+" / "+counts.active());
        }
        if(trial!=null) {
            trial.report(out);
            TrialData.verify(db,shape,out);
        }
        if(header) results.println(String.join(",",out.keySet()));
        header=false;
        results.println(String.join(",",out.values().stream().map(v -> v instanceof Double d ? "%.5f".formatted(d) : v.toString()).toList()));
        results.flush();
        trace.flush();
        sql.flush();
        System.out.printf("LOAD %s sent=%s dropped=%s committed=%s full=%s p95=%.2f cpu=%.1f pending=%s checks=%s%n",
                id,out.get("sent"),out.get("drops"),out.get("orders"),out.get("full"),out.get("p95_ms"),
                out.get("app_cpu_pct"),out.get("pending_peak"),checks.sum());
        if((!sessionAuth && checks.sum()!=audit.requests.size()) || (long)out.get("deadlocks")!=0 ||
                (int)out.get("db_connections_peak")==0 || (long)out.get("write_tx")!=(int)out.get("orders"))
            throw new IllegalStateException("Check instrumentation: "+id);
    }
}
