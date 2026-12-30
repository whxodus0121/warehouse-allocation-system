package load;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.inventory.InventoryRepository;
import com.warehouse.order.OrderRepository;
import com.warehouse.product.ProductService;
import com.warehouse.reservation.ReservationService;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

// Loaded explicitly for the detailed runs only. No production beans or SQL are replaced.
public class Stages implements Filter, Ordered {
    private static final ThreadLocal<Stages> current=new ThreadLocal<>();
    private static final Map<String,Stages> observations=new ConcurrentHashMap<>();
    private final Map<String,Long> times=new HashMap<>();
    private final Set<Long> reserved=new TreeSet<>();
    private final Set<Long> locked=new TreeSet<>();

    @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE+10; }

    @Override public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String key=((HttpServletRequest)request).getHeader("Idempotency-Key");
        if(key==null) {
            chain.doFilter(request,response);
            return;
        }
        var sample=new Stages();
        current.set(sample);
        mark("request");
        try {
            chain.doFilter(request,response);
        } finally {
            observations.put(key,sample);
            current.remove();
        }
    }

    static void reset() { observations.clear(); }

    static void mark(String name) {
        var sample=current.get();
        if(sample!=null) sample.times.put(name,System.nanoTime());
    }

    @Bean
    static BeanPostProcessor traceMethods() {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean,String name) {
                if(!(bean instanceof IdempotencyService || bean instanceof ProductService ||
                        bean instanceof InventoryRepository || bean instanceof AllocationCandidateRepository ||
                        bean instanceof AllocationService || bean instanceof OrderRepository ||
                        bean instanceof ReservationService)) return bean;
                MethodInterceptor timer=call -> {
                    var sample=current.get();
                    String method=call.getMethod().getName();
                    if(sample==null || !sample.times.containsKey("begin")) return call.proceed();
                    if(method.equals("lockByIds")) mark("locking");
                    if(method.equals("choose")) mark("choosing");
                    Object result=call.proceed();
                    switch(method) {
                        case "claim", "findActiveProducts", "find", "choose", "saveAndFlush", "hold", "complete" ->
                            mark(method);
                        case "lockByIds" -> {
                            mark("locked");
                            for(Object id:(List<?>)result) sample.locked.add((Long)id);
                        }
                        default -> { }
                    }
                    return result;
                };
                if(bean instanceof Advised proxy && !proxy.isFrozen()) {
                    proxy.addAdvice(0,timer);
                    return bean;
                }
                var factory=new ProxyFactory(bean);
                factory.setProxyTargetClass(!(bean instanceof OrderRepository));
                factory.addAdvice(timer);
                return factory.getProxy();
            }
        };
    }

    static void report(Path dir,String id,Statement db,Audit audit,Map<String,Object> out)
            throws Exception {
        if(observations.isEmpty()) return;
        if(observations.size()!=audit.requests.size()) throw new IllegalStateException("Trace coverage");
        try(var r=db.executeQuery("""
                SELECT k.request_key,r.inventory_id,i.warehouse_id,o.customer_id
                FROM idempotency_keys k JOIN orders o ON o.id=(k.response_body::jsonb->>'orderId')::bigint
                JOIN order_items oi ON oi.order_id=o.id JOIN reservations r ON r.order_item_id=oi.id
                JOIN inventory i ON i.id=r.inventory_id WHERE r.status='HELD'
                """)) {
            while(r.next()) {
                var v=observations.get(r.getString(1));
                int center=audit.shape.equals("split") ? (r.getInt(4)-1)%5+1 : 1;
                if(audit.shape.equals("distinct")) center=r.getInt(4)+5;
                if(!v.locked.contains(r.getLong(2)) || !v.reserved.add(r.getLong(2)) || r.getInt(3)!=center)
                    throw new IllegalStateException("Unexpected reservation center");
            }
        }
        int width=audit.shape.equals("multi")?3:1;
        var ordered=new ArrayList<>(observations.values());
        ordered.sort(java.util.Comparator.comparingLong(s -> s.times.get("request")));
        var active=new ArrayList<Stages>();
        long pairs=0, common=0, chosen=0;
        Set<Long> allLocked=new TreeSet<>(),allReserved=new TreeSet<>();
        for(var v:ordered) {
            if(v.locked.size()!=width*5 || v.reserved.size()!=width)
                throw new IllegalStateException("Invalid lock or reservation count: "+v.times.keySet());
            allLocked.addAll(v.locked);
            allReserved.addAll(v.reserved);
            active.removeIf(other -> other.times.get("committed")<=v.times.get("request"));
            for(var other:active) {
                pairs++;
                if(!Collections.disjoint(v.locked,other.locked)) common++;
                if(!Collections.disjoint(v.reserved,other.reserved)) chosen++;
            }
            active.add(v);
        }
        if((audit.shape.equals("distinct") && (chosen!=0 || pairs!=common || allReserved.size()!=64)) ||
           (audit.shape.equals("disjoint") && common!=0) ||
           (audit.shape.equals("hot") && chosen!=pairs) ||
           (audit.shape.equals("split") && (common!=pairs || allReserved.size()!=5 || chosen==pairs)))
            throw new IllegalStateException("Unexpected overlap");
        out.put("locked_per_order",width*5);
        out.put("reserved_per_order",width);
        out.put("locked_distinct",allLocked.size());
        out.put("candidate_rows",allLocked.size());
        out.put("reserved_distinct",allReserved.size());
        out.put("concurrent_pairs",pairs);
        out.put("candidate_pairs",common);
        out.put("reservation_pairs",chosen);
        Path file=dir.resolve("stages.csv");
        try(var writer=Files.newBufferedWriter(file,java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND)) {
            if(Files.size(file)==0) writer.write("id,stage,n,mean_ms,p50_ms,p95_ms,p99_ms\n");
            for(String step:List.of("prewrite request begin","claim begin claim","validation claim findActiveProducts",
                    "prepare findActiveProducts locking","lock locking locked","refresh locked find",
                    "plan find choose","save_flush choose saveAndFlush","reserve saveAndFlush hold",
                    "response hold complete","return complete preCommit","commit preCommit committed",
                    "choose_only choosing choose","postlock locked committed","write begin committed")) {
                var parts=step.split(" ");
                double[] values=ordered.stream().mapToDouble(s ->
                        (s.times.get(parts[2])-s.times.get(parts[1]))/1e6).sorted().toArray();
                int n=values.length;
                if(values[0]<0) throw new IllegalStateException(step);
                writer.write("%s,%s,%d,%.6f,%.6f,%.6f,%.6f%n".formatted(id,parts[0],n,
                        java.util.Arrays.stream(values).average().orElseThrow(),values[(n-1)/2],
                        values[(int)Math.ceil(n*.95)-1],values[(int)Math.ceil(n*.99)-1]));
            }
        }
    }
}
