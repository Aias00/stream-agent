package org.streamagent;

import org.streamagent.domain.admin.AdminDirectory;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.security.CredentialHasher;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SharedKnowledge;
import org.streamagent.domain.security.TenantAdminAccountSettings;
import org.streamagent.domain.security.TenantAdministration;
import org.streamagent.domain.security.UserLoginSettings;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.domain.tools.ToolSettings;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.model.ModelSettings;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class TenantAdministrationTest {
    static Stream<String> databases(){return DurableStoreTest.databases();}
    static final Set<String> ENVELOPE=Set.of("runs:read","runs:execute");
    static OrganizationAccess.Role role(String id,long revision,Set<String> scopes,Set<String> agents){return new OrganizationAccess.Role(id,revision,id,true,scopes,agents,0);}
    static OrganizationAccess.Member member(String id,long revision,boolean enabled,String...roles){return new OrganizationAccess.Member(id,revision,id,enabled,Set.of(roles),0);}
    static final class Setup {
        final DurableStoreTest.Fixture f;final UserAccessPolicyTest.Setup s;final OrganizationAccess org;final TenantAdministration service;final UserLogins logins;final SharedKnowledge knowledge;
        Setup(DurableStoreTest.Fixture f,boolean grant) {this(f,grant,false);}
        Setup(DurableStoreTest.Fixture f,boolean grant,boolean loginEnabled) {
            this.f=f;s=new UserAccessPolicyTest.Setup(f);org=new OrganizationAccess(f.db,s.json,s.governance,f.store,s.audit);
            var beans=new StaticListableBeanFactory();beans.addBean("organizations",org);ReflectionTestUtils.setField(s.security,"organizations",beans.getBeanProvider(OrganizationAccess.class));
            var settings=new ToolSettings(false,false,List.of(),8,3,20000,8000,24000,"");var agents=new AgentConfiguration(f.db,s.tx,s.json,new ModelSettings(),settings,16000,4,2);
            var directory=new AdminDirectory(f.db,s.json,s.policy);
            var loginSettings=new UserLoginSettings(loginEnabled,false,"",30000,60000,4,12,120);
            logins=new UserLogins(f.db,f.store,s.governance,org,s.policy,s.audit,new CredentialHasher(loginSettings),loginSettings,s.json);
            var loginBeans=new StaticListableBeanFactory();loginBeans.addBean("logins",logins);ReflectionTestUtils.setField(s.security,"logins",loginBeans.getBeanProvider(UserLogins.class));
            knowledge=new SharedKnowledge(f.db,s.json,f.store,s.governance,org,s.security,s.audit);
            service=new TenantAdministration(f.db,s.json,s.governance,f.store,s.security,org,agents,directory,s.audit,logins,new TenantAdminAccountSettings(),knowledge);
            for(String tenant:List.of("a","A","other")) {
                org.update(new OrganizationAccess.Organization(tenant,0,tenant,true,true,0),"platform");
                org.updateRole(tenant,role("administrator",0,Set.of("runs:read","runs:execute","knowledge:write"),Set.of("default")),"platform");
                org.updateRole(tenant,role("writer",0,ENVELOPE,Set.of("default")),"platform");
                org.updateRole(tenant,role("reader",0,Set.of("runs:read"),Set.of("default")),"platform");
                org.updateRole(tenant,role("wide",0,Set.of("tools:write"),Set.of("default")),"platform");
                org.updateRole(tenant,role("all_agents",0,ENVELOPE,null),"platform");
                org.updateMember(tenant,member("admin",0,true,"administrator"),"platform");
                org.updateMember(tenant,member("alice",0,true,"writer"),"platform");
                org.updateMember(tenant,member("powerful",0,true,"wide"),"platform");
            }
            if(grant)service.updateGrant("a",new TenantAdministration.Grant("admin",0,true,TenantAdministration.CAPABILITIES,ENVELOPE,Set.of("default"),0),"platform");
        }
        String jwt(String tenant,String user){try{return SessionSecurityTest.token(tenant,user,"runs:read runs:execute knowledge:write tenant:admin","test-issuer","test-app",System.currentTimeMillis()+120000);}catch(Exception ex){throw new RuntimeException(ex);}}
        String jwt(){return jwt("a","admin");}
        TenantAdministration.Grant update(boolean enabled,Set<String> capabilities){var old=service.grant("a","admin");return service.updateGrant("a",new TenantAdministration.Grant("admin",old.revision(),enabled,capabilities,ENVELOPE,Set.of("default"),0),"platform");}
    }

    @ParameterizedTest @MethodSource("databases")
    void authorityIsExplicitTenantBoundAndAuditContainsNoOtherTenantOrCredentialAdministration(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var s=new Setup(f,true);String jwt=s.jwt();
            assertEquals("a",s.service.overview(jwt).get("tenant"));
            assertThrows(TenantAdministration.Denied.class,()->s.service.overview(s.jwt("other","admin")));
            assertThrows(TenantAdministration.Denied.class,()->s.service.overview(s.jwt("A","admin")));
            assertThrows(TenantAdministration.Denied.class,()->s.service.overview(s.jwt("a","alice")));
            var saved=s.service.updateRole(jwt,role("support",0,Set.of("runs:read"),Set.of("default")));assertEquals(1,saved.revision());
            s.service.updateMember(jwt,member("bob",0,true,"support"));assertEquals(Set.of("support"),s.org.member("a","bob").roleIds());assertEquals(0,s.org.member("other","bob").revision());
            s.s.audit.record("platform","a","secret","account_password_reset",Map.of("private","not-for-delegates"));
            s.s.audit.record("platform","other","private","organization_member_updated",Map.of("private","other-tenant"));
            String audit=s.s.json.valueToTree(s.service.audit(jwt,100,0)).toString();
            assertTrue(audit.contains("administrator_user"));assertTrue(audit.contains("delegated_change"));assertFalse(audit.contains("not-for-delegates"));assertFalse(audit.contains("other-tenant"));
            assertThrows(IllegalArgumentException.class,()->s.service.audit(jwt,101,0));
            String cursorAudit=s.s.json.valueToTree(s.service.auditCursor(jwt,100,"")).toString();
            assertTrue(cursorAudit.contains("delegated_change"));assertFalse(cursorAudit.contains("not-for-delegates"));assertFalse(cursorAudit.contains("other-tenant"));
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void capabilitiesAreIndependentAndNeverGrantPlatformOrBusinessAuthorityImplicitly(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var s=new Setup(f,true);s.update(true,Set.of("members"));String jwt=s.jwt();
            assertNotNull(s.service.members(jwt,"",50));assertNotNull(s.service.roles(jwt));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateRole(jwt,role("new",0,ENVELOPE,Set.of("default"))));
            assertThrows(TenantAdministration.Denied.class,()->s.service.audit(jwt,50,0));
            assertThrows(TenantAdministration.Denied.class,()->s.service.auditCursor(jwt,50,""));
            s.update(true,Set.of("roles"));assertThrows(TenantAdministration.Denied.class,()->s.service.members(jwt,"",50));
            s.service.updateRole(jwt,role("new",0,Set.of("runs:read"),Set.of("default")));
            assertEquals(Set.of("runs:read","runs:execute","knowledge:write"),s.s.security.currentIdentity(jwt).permissions());
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void cannotModifyCurrentOrFormerAdministratorsOrAnyOfTheirAssignedRoles(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var s=new Setup(f,true);String jwt=s.jwt();
            assertEquals(false,s.service.member(jwt,"admin").get("editable"));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateMember(jwt,member("admin",1,true,"writer")));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateRole(jwt,role("administrator",1,Set.of("runs:read"),Set.of("default"))));
            s.org.updateMember("a",member("retired",0,true,"reader"),"platform");
            s.service.updateGrant("a",new TenantAdministration.Grant("retired",0,false,Set.of(),Set.of(),Set.of(),0),"platform");
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateMember(jwt,member("retired",1,false)));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateRole(jwt,role("reader",1,Set.of("runs:read"),Set.of("default"))));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateMember(jwt,member("new",0,true,"reader")));
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void newAndExistingRolesAndBothSidesOfMemberAssignmentsStayInsideTheEnvelope(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var s=new Setup(f,true);String jwt=s.jwt();
            for(var requested:List.of(role("wide",1,Set.of("runs:read"),Set.of("default")),role("escalation",0,Set.of("tools:write"),Set.of("default")),role("wildcard",0,ENVELOPE,null),role("foreign",0,ENVELOPE,Set.of("secret"))))
                assertThrows(TenantAdministration.Denied.class,()->s.service.updateRole(jwt,requested));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateMember(jwt,member("alice",1,true,"wide")));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateMember(jwt,member("alice",1,true,"all_agents")));
            assertThrows(TenantAdministration.Denied.class,()->s.service.updateMember(jwt,member("powerful",1,false)));
            assertThrows(OrganizationAccess.Missing.class,()->s.service.updateMember(jwt,member("alice",1,true,"unknown")));
            String roles=s.s.json.valueToTree(s.service.roles(jwt)).toString();assertFalse(roles.contains("all_agents"));assertFalse(roles.contains("administrator"));assertFalse(roles.contains("wide"));
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void grantRevocationMemberDisableAndTenantBlockAffectAnExistingSignedIdentity(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var s=new Setup(f,true);String jwt=s.jwt();s.update(false,TenantAdministration.CAPABILITIES);
            assertThrows(TenantAdministration.Denied.class,()->s.service.members(jwt,"",50));s.update(true,TenantAdministration.CAPABILITIES);
            s.org.updateMember("a",member("admin",1,false,"administrator"),"platform");
            assertThrows(org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class,()->s.service.overview(jwt));
            s.org.updateMember("a",member("admin",2,true,"administrator"),"platform");s.s.governance.block("a","admin",true);
            assertThrows(org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class,()->s.service.overview(jwt));
            s.s.governance.block("a","admin",false);s.s.governance.block("a","",true);
            assertThrows(org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class,()->s.service.overview(jwt));
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void authorizationIsRecheckedAfterWaitingForAConcurrentGrantRevocation(String backend)throws Exception {
        try(var f=new DurableStoreTest.Fixture(backend);var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var s=new Setup(f,true);var locked=new CountDownLatch(1);var release=new CountDownLatch(1);String jwt=s.jwt();
            var revoke=threads.submit(()->s.s.governance.tenant("a",()->{s.update(false,TenantAdministration.CAPABILITIES);locked.countDown();try{assertTrue(release.await(5,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}return null;}));
            assertTrue(locked.await(5,TimeUnit.SECONDS));var waiting=threads.submit(()->s.service.updateMember(jwt,member("alice",1,false)));
            try{Thread.sleep(100);assertFalse(waiting.isDone());}finally{release.countDown();}
            revoke.get(5,TimeUnit.SECONDS);var failure=assertThrows(ExecutionException.class,()->waiting.get(5,TimeUnit.SECONDS));assertInstanceOf(TenantAdministration.Denied.class,failure.getCause());assertTrue(s.org.member("a","alice").enabled());
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void concurrentEditsUseRevisionsAndGrantChangesAreAuditedAtomically(String backend)throws Exception {
        try(var f=new DurableStoreTest.Fixture(backend);var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var s=new Setup(f,true);String jwt=s.jwt();var gate=new CountDownLatch(1);var futures=new ArrayList<Future<Boolean>>();
            for(int i=0;i<2;i++)futures.add(threads.submit(()->{gate.await();try{s.service.updateMember(jwt,member("alice",1,false));return true;}catch(OrganizationAccess.Conflict ex){return false;}}));
            gate.countDown();int wins=0;for(var future:futures)if(future.get(10,TimeUnit.SECONDS))wins++;assertEquals(1,wins);
            var old=s.service.grant("a","admin");f.db.execute("DROP TABLE agent_admin_audit");assertThrows(org.springframework.dao.DataAccessException.class,()->s.update(false,TenantAdministration.CAPABILITIES));assertEquals(old,s.service.grant("a","admin"));
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void auditFailureRollsBackMemberRevocationRunCancellationAndToolFencing(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var s=new Setup(f,true);var c=s.s.create("a","alice");var binding=s.s.attach(c);var accepted=f.store.accept(binding,DurableStoreTest.command(1,"working"));var run=f.store.claim(accepted.runId(),"worker",30000);
            var ledger=new ToolLedger(f.db,f.store);ledger.start(run,1,"provider","fixture","{}","schema",true);
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(org.springframework.dao.DataAccessException.class,()->s.service.updateMember(s.jwt(),member("alice",1,false)));
            assertTrue(s.org.member("a","alice").enabled());assertTrue(f.store.active(run));assertTrue(f.store.owns(binding));assertEquals("STARTED",ledger.calls(run.sessionId(),run.id()).getFirst().get("status"));
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void v18UpgradePreservesExistingDataAndDoesNotAutomaticallyDelegate(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            org.flywaydb.core.Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).load().clean();org.flywaydb.core.Flyway.configure().dataSource(f.db.getDataSource()).target("18").load().migrate();
            f.legacyOutput(true);
            var s=new Setup(f,false);var c=s.s.create("a","alice");var binding=s.s.attach(c);var queued=f.store.accept(binding,DurableStoreTest.command(1,"preserve"));var run=f.store.claim(queued.runId(),"worker",30000);var before=s.org.member("a","admin");
            org.flywaydb.core.Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();assertEquals(before,s.org.member("a","admin"));assertEquals(run,f.store.run(run.id()));assertTrue(f.store.owns(binding));
            f.legacyOutput(false);
            assertEquals(0,s.service.grant("a","admin").revision());assertThrows(TenantAdministration.Denied.class,()->s.service.overview(s.jwt()));s.update(true,TenantAdministration.CAPABILITIES);assertNotNull(s.service.overview(s.jwt()));
        }
    }

    @ParameterizedTest @MethodSource("databases")
    void unmanagedOrganizationsAndInheritedTransactionSnapshotsCannotAuthorizeDelegation(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            var s=new Setup(f,true);String jwt=s.jwt();
            f.store.transaction(()->{assertThrows(IllegalStateException.class,()->s.service.overview(jwt));return null;});
            s.org.update(new OrganizationAccess.Organization("a",1,"a",false,true,0),"platform");
            assertThrows(TenantAdministration.Denied.class,()->s.service.overview(jwt));
            assertThrows(TenantAdministration.Denied.class,()->s.update(true,TenantAdministration.CAPABILITIES));
            s.org.update(new OrganizationAccess.Organization("a",2,"a",true,true,0),"platform");assertNotNull(s.service.overview(jwt));
        }
    }
}
