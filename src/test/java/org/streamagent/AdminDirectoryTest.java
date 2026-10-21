package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.admin.AdminDirectory;
import org.streamagent.durable.DurableStore;
import org.streamagent.security.UserAccessPolicy;
import org.streamagent.security.TenantGovernance;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AdminDirectoryTest {
    static Stream<String> databases(){return DurableStoreTest.databases();}
    final ObjectMapper json=new ObjectMapper();

    private AdminDirectory directory(DurableStoreTest.Fixture f) {
        var policies=mock(UserAccessPolicy.class);
        when(policies.get(anyString(),anyString())).thenReturn(new UserAccessPolicy.Policy(0,null,0));
        when(policies.get("Tenant-Policy","policy-user")).thenReturn(new UserAccessPolicy.Policy(1,Set.of("runs:read"),10));
        return new AdminDirectory(f.db,json,policies);
    }
    private DurableStore.Credentials session(DurableStoreTest.Fixture f,String tenant,String user,String name,List<String> permissions,long created)throws Exception {
        var c=f.store.create(UUID.randomUUID().toString());
        var identity=Map.of("tenant",tenant,"user",user,"permissions",permissions,"profile",Map.of("display_name",name,"email","PRIVATE_EMAIL_SENTINEL","locale","PRIVATE_LOCALE_SENTINEL"),"expiresAt",System.currentTimeMillis()+60000);
        f.db.update("UPDATE agent_session SET tenant_id=?,user_id=?,identity_json=?,created_at=? WHERE session_id=?",tenant,user,json.writeValueAsString(identity),created,c.session_id());return c;
    }
    private void quota(DurableStoreTest.Fixture f,String tenant) {f.db.update("INSERT INTO agent_tenant_policy(tenant_id,max_active_runs,daily_tokens,monthly_tokens,updated_at) VALUES(?,3,100,200,0)",tenant);}
    private void policy(DurableStoreTest.Fixture f,String tenant,String user) {f.db.update("INSERT INTO agent_user_policy(tenant_id,user_id,revision,permissions_json,updated_at) VALUES(?,?,1,'[\"runs:read\"]',10)",tenant,user);}
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> items(Map<String,Object> page){return (List<Map<String,Object>>)page.get("items");}
    private static long value(Map<String,Object> item,String field){return ((Number)item.get(field)).longValue();}

    @ParameterizedTest @MethodSource("databases") void paginatesKnownTenantsAndUsersAndOnlyExposesIdentityWhitelist(String backend)throws Exception {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var first=session(f,"Tenant-A","alice","Alice Old",List.of("runs:read","runs:execute"),10);
            var latest=session(f,"Tenant-A","alice","Alice Latest",List.of("runs:read","tool:math_calculate"),20);
            session(f,"Tenant-B","bob","Bob",List.of("runs:read"),10);f.store.create("anonymous_session");
            quota(f,"Tenant-A");quota(f,"Tenant-Empty");policy(f,"Tenant-Policy","policy-user");
            f.db.update("INSERT INTO agent_identity_block(tenant_id,user_id,created_at) VALUES('Tenant-A','charlie',0)");
            var binding=f.store.attach(first.session_id(),first.resume_token(),first.client_stream_id(),0);
            f.store.accept(binding,DurableStoreTest.command(1,"one active authenticated task"));
            var d=directory(f);var counts=d.overviewCounts();
            assertEquals(4,value(counts,"tenants"));assertEquals(4,value(counts,"users"));assertEquals(3,value(counts,"sessions"));assertEquals(1,value(counts,"activeRuns"));
            var firstPage=d.tenants(2,0);assertEquals(true,firstPage.get("hasMore"));assertEquals(2,firstPage.get("limit"));assertEquals(0,firstPage.get("offset"));
            assertEquals(List.of("Tenant-A","Tenant-B"),items(firstPage).stream().map(row->row.get("tenantId")).toList());
            var a=items(firstPage).getFirst();assertEquals(3,value(a,"maxActiveRuns"));assertEquals(100,value(a,"dailyTokens"));assertEquals(200,value(a,"monthlyTokens"));
            assertEquals(2,value(a,"userCount"));assertEquals(2,value(a,"sessionCount"));assertEquals(1,value(a,"activeRuns"));assertEquals(false,a.get("blocked"));
            var secondPage=d.tenants(2,2);assertEquals(false,secondPage.get("hasMore"));assertEquals(List.of("Tenant-Empty","Tenant-Policy"),items(secondPage).stream().map(row->row.get("tenantId")).toList());
            assertEquals(16,value(items(secondPage).get(1),"maxActiveRuns"));assertEquals(1000000,value(items(secondPage).get(1),"dailyTokens"));
            var users=d.users("Tenant-A",1,0);assertEquals(true,users.get("hasMore"));var alice=items(users).getFirst();
            assertEquals("alice",alice.get("userId"));assertEquals("Alice Latest",alice.get("displayName"));assertEquals(2,value(alice,"sessionCount"));assertEquals(1,value(alice,"activeRuns"));
            assertEquals(List.of("runs:execute","runs:read","tool:math_calculate"),alice.get("observedPermissions"));
            assertNull(((UserAccessPolicy.Policy)alice.get("policy")).permissions());
            var blocked=items(d.users("Tenant-A",1,1)).getFirst();assertEquals("charlie",blocked.get("userId"));assertEquals("charlie",blocked.get("displayName"));assertEquals(true,blocked.get("blocked"));
            var policyOnly=items(d.users("Tenant-Policy",100,0)).getFirst();assertEquals("policy-user",policyOnly.get("userId"));assertEquals(Set.of("runs:read"),((UserAccessPolicy.Policy)policyOnly.get("policy")).permissions());
            String rendered=json.writeValueAsString(List.of(counts,firstPage,secondPage,users));
            for(String secret:List.of("PRIVATE_EMAIL_SENTINEL","PRIVATE_LOCALE_SENTINEL",first.resume_token(),first.client_stream_id(),first.session_id(),latest.session_id(),"identity_json","profile","token_hash"))assertFalse(rendered.contains(secret),secret);
        }
    }

    @ParameterizedTest @MethodSource("databases") void preservesTenantAndUserCaseAndPropagatesTenantBlocks(String backend)throws Exception {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            session(f,"Tenant-A","Alice","Upper",List.of("runs:execute"),1);
            session(f,"Tenant-A","alice","Lower User",List.of("runs:read"),1);
            session(f,"tenant-a","Alice","Lower Tenant",List.of("knowledge:read"),1);
            f.db.update("INSERT INTO agent_identity_block(tenant_id,user_id,created_at) VALUES('Tenant-A','',0)");
            var d=directory(f);var upper=items(d.users("Tenant-A",100,0));var lower=items(d.users("tenant-a",100,0));
            assertEquals(List.of("Alice","alice"),upper.stream().map(row->row.get("userId")).toList());assertEquals(1,lower.size());
            assertEquals("Upper",upper.getFirst().get("displayName"));assertEquals("Lower User",upper.get(1).get("displayName"));assertEquals("Lower Tenant",lower.getFirst().get("displayName"));
            assertTrue(upper.stream().allMatch(row->Boolean.TRUE.equals(row.get("blocked"))));assertEquals(false,lower.getFirst().get("blocked"));
            assertEquals(List.of("knowledge:read"),lower.getFirst().get("observedPermissions"));
            assertEquals(2,value(d.overviewCounts(),"tenants"));assertEquals(3,value(d.overviewCounts(),"users"));
            var tenants=items(d.tenants(100,0));assertEquals(true,tenants.getFirst().get("blocked"));assertEquals(false,tenants.get(1).get("blocked"));
        }
    }

    @ParameterizedTest @MethodSource("databases") void auditPagesHaveStableOrderAndLegacyDetailsAreEmpty(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            f.db.update("INSERT INTO agent_admin_audit(audit_id,tenant_id,user_id,action_name,created_at) VALUES('a','Tenant-A','alice','legacy_action',100)");
            f.db.update("INSERT INTO agent_admin_audit(audit_id,tenant_id,user_id,action_name,actor_id,details_json,created_at) VALUES('b','Tenant-A','alice','policy_updated','operator','{\"revision\":2}',100)");
            f.db.update("INSERT INTO agent_admin_audit(audit_id,tenant_id,user_id,action_name,actor_id,details_json,created_at) VALUES('c','tenant-a','alice','other_tenant','operator','[]',90)");
            var d=directory(f);var first=d.audit(null,1,0);assertEquals(true,first.get("hasMore"));var row=items(first).getFirst();
            assertEquals("b",row.get("auditId"));assertEquals("operator",row.get("actorId"));assertEquals("policy_updated",row.get("action"));assertEquals(Map.of("revision",2),row.get("details"));assertEquals(100,value(row,"createdAt"));
            var second=items(d.audit("Tenant-A",1,1)).getFirst();assertEquals("a",second.get("auditId"));assertEquals("",second.get("actorId"));assertEquals(Map.of(),second.get("details"));
            assertEquals(false,d.audit("Tenant-A",1,1).get("hasMore"));assertEquals(List.of("c"),items(d.audit("tenant-a",100,0)).stream().map(item->item.get("auditId")).toList());
            assertEquals(Map.of(),items(d.audit("tenant-a",100,0)).getFirst().get("details"));
            f.db.update("UPDATE agent_admin_audit SET details_json='{invalid' WHERE audit_id='a'");assertEquals(Map.of(),items(d.audit("Tenant-A",1,1)).getFirst().get("details"));
        }
    }

    @ParameterizedTest @MethodSource("databases") void rejectsInvalidPagesAndIgnoresMalformedOrMismatchedIdentityMetadata(String backend)throws Exception {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var c=session(f,"tenant-a","alice","Invalid\nName",List.of("runs:read","tool:*","contains spaces"),1);
            var mismatch=session(f,"tenant-a","alice","Cross User",List.of("private:scope"),2);
            f.db.update("UPDATE agent_session SET identity_json=? WHERE session_id=?",json.writeValueAsString(Map.of("tenant","tenant-a","user","eve","profile",Map.of("display_name","OTHER_USER_SECRET"),"permissions",List.of("other:user"))),mismatch.session_id());
            var malformed=session(f,"tenant-a","alice","Malformed",List.of(),3);f.db.update("UPDATE agent_session SET identity_json='{invalid' WHERE session_id=?",malformed.session_id());
            var d=directory(f);var row=items(d.users("tenant-a",100,0)).getFirst();assertEquals("alice",row.get("displayName"));assertEquals(List.of("runs:read"),row.get("observedPermissions"));
            for(int limit:List.of(0,-1,101))assertThrows(IllegalArgumentException.class,()->d.tenants(limit,0));
            for(int offset:List.of(-1,10001)){assertThrows(IllegalArgumentException.class,()->d.tenants(1,offset));assertThrows(IllegalArgumentException.class,()->d.audit(null,1,offset));}
            assertThrows(IllegalArgumentException.class,()->d.users("tenant-a' OR '1'='1",1,0));assertThrows(IllegalArgumentException.class,()->d.audit("",1,0));
            assertThrows(IllegalArgumentException.class,()->d.users(null,1,0));assertTrue(items(d.tenants(100,10000)).isEmpty());
            String rendered=json.writeValueAsString(row);assertFalse(rendered.contains("OTHER_USER_SECRET"));assertFalse(rendered.contains(c.resume_token()));
        }
    }

    @ParameterizedTest @MethodSource("databases") void importedBlockedTenantAppearsWithTheActualDeploymentQuotaDefaults(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            f.db.update("INSERT INTO agent_identity_block(tenant_id,user_id,created_at) VALUES('imported-tenant','',0)");
            var d=directory(f);var tx=new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var governance=new TenantGovernance(f.db,tx,true,7,1700,2700);ReflectionTestUtils.setField(d,"governance",governance);
            assertEquals(1,value(d.overviewCounts(),"tenants"));var row=items(d.tenants(100,0)).getFirst();
            assertEquals("imported-tenant",row.get("tenantId"));assertEquals(true,row.get("blocked"));assertEquals(7,value(row,"maxActiveRuns"));
            assertEquals(1700,value(row,"dailyTokens"));assertEquals(2700,value(row,"monthlyTokens"));assertEquals(0,value(row,"sessionCount"));
            assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM agent_tenant_policy",Integer.class));
        }
    }
}
