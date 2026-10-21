package org.streamagent.admin;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.streamagent.deployment.EnabledRole;
import org.streamagent.durable.DatabaseTasks;
import org.streamagent.security.*;
import org.streamagent.tools.ToolSettings;
import reactor.core.publisher.Mono;
import java.util.*;
import java.util.function.*;

/** Browser administration remains separate from user/session capabilities and the legacy ops key API. */
@RestController
@EnabledRole("gateway")
@RequestMapping("/api/admin/console")
public class ConsoleController {
    private final DatabaseTasks tasks;
    private final AdminSecurity admin;
    private final SessionSecurity identities;
    private final AgentConfiguration agents;
    private final AdminDirectory directory;
    private final UserAccessPolicy users;
    private final TenantGovernance governance;
    private final ToolSettings tools;
    private final JdbcTemplate db;
    public ConsoleController(DatabaseTasks tasks,AdminSecurity admin,SessionSecurity identities,AgentConfiguration agents,AdminDirectory directory,UserAccessPolicy users,TenantGovernance governance,ToolSettings tools,JdbcTemplate db) {
        this.tasks=tasks;this.admin=admin;this.identities=identities;this.agents=agents;this.directory=directory;this.users=users;this.governance=governance;this.tools=tools;this.db=db;
    }
    @ModelAttribute void noStore(ServerHttpResponse response){response.getHeaders().setCacheControl("no-store");response.getHeaders().set("Pragma","no-cache");response.getHeaders().set("X-Content-Type-Options","nosniff");}
    public record LoginBody(String key){}
    public record Permissions(long revision,Set<String> permissions,Set<String> allowedAgents){}
    public record Block(Boolean blocked){}
    private Map<String,Object> session(AdminSecurity.Session session){return Map.of("authenticated",true,"csrfToken",session.csrfToken(),"expiresAt",session.expiresAt(),"authenticationEnabled",identities.enabled(),"userAuthenticationEnabled",identities.enabled());}
    @PostMapping("/login") public Mono<ResponseEntity<Map<String,Object>>> login(ServerHttpRequest request,@RequestBody LoginBody body) {
        return tasks.call(()->{var login=admin.login(request,body.key());return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE,login.cookie().toString()).body(session(login.session()));});
    }
    @GetMapping("/session") public Mono<Map<String,Object>> session(ServerHttpRequest request){return tasks.call(()->session(admin.authenticate(request,false)));}
    @PostMapping("/logout") public Mono<ResponseEntity<Void>> logout(ServerHttpRequest request){return tasks.call(()->ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE,admin.logout(request).toString()).build());}
    private <T>Mono<T> read(ServerHttpRequest request,Supplier<T> work){return tasks.call(()->{admin.authenticate(request,false);return work.get();});}
    private <T>Mono<T> write(ServerHttpRequest request,boolean requireIdentity,Function<String,T> work) {
        return tasks.call(()->{var session=admin.authenticate(request,true);if(requireIdentity && !identities.enabled())throw new AdminSecurity.Rejected(HttpStatus.CONFLICT,"user_authentication_disabled");return work.apply(session.actor());});
    }
    @GetMapping("/overview") public Mono<Map<String,Object>> overview(ServerHttpRequest request) {
        return read(request,()->Map.of("authenticationEnabled",identities.enabled(),"userAuthenticationEnabled",identities.enabled(),"provider",agents.providerOverview(),"deploymentTools",Map.of("enabled",tools.enabled(),"allowWrites",tools.allowWrites(),"allowed",tools.allowed()),"counts",directory.overviewCounts(),"permissions",permissions()));
    }
    @GetMapping("/agents") public Mono<Map<String,Object>> agents(ServerHttpRequest request){return read(request,()->Map.of("items",agents.list()));}
    @GetMapping("/agents/{id}") public Mono<AgentConfiguration.Configuration> agent(ServerHttpRequest request,@PathVariable String id){return read(request,()->agents.get(id));}
    @PostMapping("/agents") @ResponseStatus(HttpStatus.CREATED) public Mono<AgentConfiguration.Configuration> createAgent(ServerHttpRequest request,@RequestBody AgentConfiguration.Configuration configuration){return write(request,false,actor->agents.create(configuration,actor));}
    @PutMapping("/agents/{id}") public Mono<AgentConfiguration.Configuration> updateAgent(ServerHttpRequest request,@PathVariable String id,@RequestBody AgentConfiguration.Configuration configuration){return write(request,false,actor->{if(!id.equals(configuration.id()))throw new IllegalArgumentException("agent id is immutable");return agents.update(configuration,actor);});}
    @GetMapping("/tenants") public Mono<Map<String,Object>> tenants(ServerHttpRequest request,@RequestParam(defaultValue="50")int limit,@RequestParam(defaultValue="0")int offset){return read(request,()->directory.tenants(limit,offset));}
    @GetMapping("/tenants/{tenant}/users") public Mono<Map<String,Object>> users(ServerHttpRequest request,@PathVariable String tenant,@RequestParam(defaultValue="50")int limit,@RequestParam(defaultValue="0")int offset){return read(request,()->directory.users(tenant,limit,offset));}
    @GetMapping("/tenants/{tenant}/users/{user}/permissions") public Mono<UserAccessPolicy.Policy> permissions(ServerHttpRequest request,@PathVariable String tenant,@PathVariable String user){return read(request,()->users.get(tenant,user));}
    @PutMapping("/tenants/{tenant}/users/{user}/permissions") public Mono<UserAccessPolicy.Policy> updatePermissions(ServerHttpRequest request,@PathVariable String tenant,@PathVariable String user,@RequestBody Permissions policy) {
        return write(request,true,actor->{if(policy.allowedAgents()!=null){if(policy.allowedAgents().size()>64)throw new IllegalArgumentException("too many agent permissions");for(String id:policy.allowedAgents())agents.get(id);}return users.update(tenant,user,policy.permissions(),policy.allowedAgents(),policy.revision(),actor);});
    }
    @PutMapping("/tenants/{tenant}/users/{user}/blocked") public Mono<Map<String,Boolean>> blockUser(ServerHttpRequest request,@PathVariable String tenant,@PathVariable String user,@RequestBody Block block) {
        return write(request,true,actor->{if(block.blocked()==null)throw new IllegalArgumentException("blocked required");governance.block(tenant,user,block.blocked(),actor);return Map.of("blocked",block.blocked());});
    }
    @PutMapping("/tenants/{tenant}/blocked") public Mono<Map<String,Boolean>> blockTenant(ServerHttpRequest request,@PathVariable String tenant,@RequestBody Block block) {
        return write(request,true,actor->{if(block.blocked()==null)throw new IllegalArgumentException("blocked required");governance.block(tenant,"",block.blocked(),actor);return Map.of("blocked",block.blocked());});
    }
    @GetMapping("/tenants/{tenant}/quota") public Mono<TenantGovernance.Policy> quota(ServerHttpRequest request,@PathVariable String tenant) {
        return read(request,()->{TenantGovernance.validateId(tenant);var policies=db.query("SELECT max_active_runs,daily_tokens,monthly_tokens FROM agent_tenant_policy WHERE tenant_id=?",(r,i)->new TenantGovernance.Policy(r.getInt(1),r.getLong(2),r.getLong(3)),tenant);return policies.isEmpty()?governance.defaults():policies.getFirst();});
    }
    @PutMapping("/tenants/{tenant}/quota") public Mono<TenantGovernance.Policy> quota(ServerHttpRequest request,@PathVariable String tenant,@RequestBody TenantGovernance.Policy policy){return write(request,true,actor->{governance.update(tenant,policy,actor);return governance.policy(tenant);});}
    @GetMapping("/audit") public Mono<Map<String,Object>> audit(ServerHttpRequest request,@RequestParam(required=false)String tenant,@RequestParam(defaultValue="50")int limit,@RequestParam(defaultValue="0")int offset){return read(request,()->directory.audit(tenant,limit,offset));}
    private List<Map<String,String>> permissions() {
        var result=new ArrayList<Map<String,String>>();
        var known=new LinkedHashMap<String,String>();known.put("runs:read","查看任务");known.put("runs:execute","执行任务");known.put("runs:cancel","取消任务");known.put("knowledge:read","读取知识");known.put("knowledge:write","管理知识");known.put("memory:read","读取记忆");known.put("memory:write","写入记忆");known.put("tools:write","使用写入工具");known.put("tenant:usage","查看租户用量");
        for(String tool:tools.allowed())known.put("tool:"+tool,"调用 "+tool);
        known.forEach((id,label)->result.add(Map.of("id",id,"label",label,"description","与已验证 JWT 权限取交集；后台配置不能增加 JWT 未授予的权限。")));return List.copyOf(result);
    }
    @ExceptionHandler(AdminSecurity.Rejected.class) public ResponseEntity<Map<String,String>> rejected(AdminSecurity.Rejected failure){return ResponseEntity.status(failure.status).body(Map.of("error",failure.code));}
    @ExceptionHandler({AgentConfiguration.Conflict.class,UserAccessPolicy.Conflict.class}) public ResponseEntity<Map<String,String>> conflict(){return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error","revision_conflict"));}
    @ExceptionHandler(AgentConfiguration.Missing.class) public ResponseEntity<Map<String,String>> missing(){return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error","agent_not_found"));}
    @ExceptionHandler(IllegalArgumentException.class) public ResponseEntity<Map<String,String>> invalid(){return ResponseEntity.badRequest().body(Map.of("error","invalid_console_request"));}
}
