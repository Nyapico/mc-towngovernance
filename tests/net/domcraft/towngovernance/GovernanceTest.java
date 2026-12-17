package net.domcraft.towngovernance;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.lang.reflect.*;
import static net.domcraft.towngovernance.GovernanceRules.*;

public final class GovernanceTest {
    private static int checks;
    private static void check(boolean value,String label) { checks++;if(!value)throw new AssertionError(label); }
    private static void rejects(Runnable task,String label) { try {task.run();throw new AssertionError(label);}catch(IllegalArgumentException expected){checks++;} }
    public static void main(String[] args) throws Exception {
        check(new Filter(Mode.OFF,Set.of()).denies("STONE")==false,"off");
        check(new Filter(Mode.ALLOW,Set.of("STONE")).denies("DIRT"),"allow list rejects missing");
        check(new Filter(Mode.DENY,Set.of("STONE")).denies("STONE"),"deny list membership");
        check(new Filter(Mode.ALL_DENY,Set.of()).denies("STONE"),"all denied");
        check(label("町の副代表").equals("町の副代表"),"Japanese label");
        check(label("😀".repeat(16)).codePointCount(0,32)==16,"Unicode codepoints");
        rejects(()->label("😀".repeat(17)),"label maximum");rejects(()->label("§aAdmin"),"format injection");rejects(()->label("a\n"+"b"),"control injection");
        Set<String> tooMany=new HashSet<>();for(int i=0;i<33;i++)tooMany.add("M"+i);rejects(()->new Filter(Mode.DENY,tooMany),"material maximum");
        Map<UUID,Role> tooManyRoles=new HashMap<>();for(int i=0;i<6;i++){UUID id=UUID.randomUUID();tooManyRoles.put(id,new Role(id,"役職"+i,Set.of()));}rejects(()->new Policy(1,false,tooManyRoles,Map.of(),Map.of()),"role maximum");
        UUID town=UUID.randomUUID(),actor=UUID.randomUUID(),role=UUID.randomUUID(),player=UUID.randomUUID();
        Policy policy=Policy.empty().next(false,Map.of(role,new Role(role,"補佐",Set.of(player))),Map.of("resident",new Filter(Mode.OFF,Set.of()),"role:"+role,new Filter(Mode.DENY,Set.of("STONE")),"trust",new Filter(Mode.ALLOW,Set.of("DIRT"))),Map.of("outlaw",Set.of(Action.BUILD)));
        check(policy.denies(List.of("resident","role:"+role),Action.ITEM_USE,"STONE"),"resident all permission does not defeat role restriction");
        check(policy.denies(List.of("trust","role:"+role),Action.ITEM_USE,"STONE"),"multiple denies compose");
        check(policy.denies(List.of("outlaw","trust"),Action.BUILD,"STONE"),"outlaw deny priority");
        check(!policy.denies(List.of("outsider"),Action.BUILD,"STONE"),"no additional deny");
        UUID target=UUID.randomUUID();
        check(entryBlocked(true,false,false,false,false,true,null,target),"normal entry denied");
        check(!entryBlocked(true,true,false,false,false,true,null,target),"war exception");
        check(!entryBlocked(true,false,false,true,false,true,null,target),"jail exception");
        check(!entryBlocked(true,false,false,false,true,true,null,target),"privileged transfer exception");
        check(!entryBlocked(true,false,false,false,false,true,target,null),"exit always allowed");
        check(!entryBlocked(true,false,false,false,false,true,target,target),"moving inside allowed");
        check(!entryBlocked(false,false,false,false,false,true,null,target),"entry default off");
        check(!entryBlocked(true,false,true,false,false,true,null,target),"explicit additional bypass");
        check(new Safety(true,true,true,true,true,false).valid(),"loaded safe land outside");
        check(!new Safety(false,true,true,true,true,false).valid(),"other world unsafe");
        check(!new Safety(true,false,true,true,true,false).valid(),"unloaded chunk unsafe");
        check(!new Safety(true,true,false,true,true,false).valid(),"inside refused town unsafe");
        check(!new Safety(true,true,true,false,true,false).valid(),"solid body collision unsafe");
        check(!new Safety(true,true,true,true,false,false).valid(),"no floor unsafe");
        check(!new Safety(true,true,true,true,true,true).valid(),"hazard floor unsafe");
        check(canEnableEntry(true,true,List.of(true,true)),"known online outlaws safe enables");
        check(!canEnableEntry(true,true,List.of(true,false)),"missing passenger safe refuses ON");
        check(!canEnableEntry(true,false,List.of(true)),"mayor inside target refuses ON");
        check(!canEnableEntry(false,true,List.of(true)),"runtime integration missing refuses ON");
        check(shouldReturnPassenger(true,true,true),"ordinary passenger still rejected");
        check(!shouldReturnPassenger(false,true,true),"privileged TP invalidates deferred return");
        check(!shouldReturnPassenger(true,false,true),"exited passenger not returned");
        check(!shouldReturnPassenger(true,true,false),"war jail outlaw policy changes stop deferred return");
        Set<String> columns=new HashSet<>();
        check(occupiedColumnsSafe(17.5,17.5,1.1,(x,z)->{columns.add(x+","+z);return true;}),"wide vehicle all clear fixture");
        check(columns.size()==9 && columns.contains("17,17"),"wide three-block AABB visits all nine columns including center");
        check(!occupiedColumnsSafe(17.5,17.5,1.1,(x,z)->x!=17 || z!=17),"central solid column rejects wide vehicle");
        check(!occupiedColumnsSafe(17.5,17.5,1.1,(x,z)->x!=17 || z!=16),"non-corner edge column hazard or floor gap rejects");
        columns.clear();check(occupiedColumnsSafe(-0.2,-0.2,0.7,(x,z)->{columns.add(x+","+z);return true;}),"negative coordinate fixture clear");
        check(columns.equals(Set.of("-1,-1","-1,0","0,-1","0,0")),"negative coordinates use floor rather than truncation");
        check(!occupiedColumnsSafe(Double.NaN,0,1,(x,z)->true),"nonfinite AABB rejected");
        check(occupiedVerticalBlocks(17.8,3)==4,"fractional vehicle Y includes top body block");
        check(occupiedVerticalBlocks(17,3)==3,"integer Y boundary has exact height");
        check(occupiedVerticalBlocks(-0.8,3)==4,"negative fractional Y includes top body block");
        Path dir=Files.createTempDirectory(Path.of(args[0]),"governance-test-");Path file=dir.resolve("policies.db");
        try(PolicyStore store=new PolicyStore(file)) {
            store.commit(town,0,policy,actor);check(store.read(town).equals(policy),"snapshot after commit");
            try {store.commit(town,0,policy,actor);throw new AssertionError("stale revision accepted");}catch(SQLException expected){checks++;}
            Policy next=policy.next(true,policy.roles(),policy.filters(),policy.denials());
            try(Connection fault=DriverManager.getConnection("jdbc:sqlite:"+file);Statement s=fault.createStatement()) { s.execute("CREATE TRIGGER reject_audit BEFORE INSERT ON audit_changes BEGIN SELECT RAISE(ABORT,'fault injected'); END"); }
            try {store.commit(town,1,next,actor);throw new AssertionError("failure ignored");}catch(SQLException expected){checks++;}
            check(store.read(town).equals(policy),"failed write preserves snapshot");
            try(Connection fault=DriverManager.getConnection("jdbc:sqlite:"+file);Statement s=fault.createStatement()) { s.execute("DROP TRIGGER reject_audit"); }
            store.commit(town,1,next,actor);check(store.read(town).equals(next),"successful next revision");
            var grant=store.beginGrant(town,player,"domclaim",false,true,actor);
            try {store.beginGrant(town,player,"domclaim",false,true,actor);throw new AssertionError("pending re-executed");}catch(SQLException expected){checks++;}
            check(store.pending().getFirst().before()==false && store.pending().getFirst().actor().equals(actor),"grant audit before and actor");
            store.resolve(grant,"OBSERVED_AFTER_DISPATCH");check(store.pending().isEmpty(),"grant resolved");
            store.beginGrant(town,player,"domplot",false,true,actor);
        }
        Path backup=dir.resolve("restore.db");Files.copy(file,backup);
        try(PolicyStore restored=new PolicyStore(backup)) { check(restored.read(town).revision()==2,"backup restored revision");check(restored.read(town).roles().get(role).members().contains(player),"backup restored assignment"); }
        try(PolicyStore reopened=new PolicyStore(file)) { check(reopened.pending().size()==1,"pending journal survives restart without retry");check(reopened.pending().getFirst().rank().equals("domplot"),"pending identity preserved"); }
        try(PolicyStore first=new PolicyStore(file);PolicyStore second=new PolicyStore(file)) {
            Policy p=first.read(town);first.commit(town,2,p.next(p.outlawEntry(),p.roles(),p.filters(),p.denials()),actor);
            try {second.commit(town,2,p.next(false,p.roles(),p.filters(),p.denials()),actor);throw new AssertionError("external revision conflict accepted");}catch(SQLException expected){checks++;}
            check(second.read(town).revision()==3,"conflict reloads current authoritative state");
        }
        try(Connection fault=DriverManager.getConnection("jdbc:sqlite:"+backup);Statement s=fault.createStatement()) { s.execute("PRAGMA user_version=99"); }
        try(PolicyStore ignored=new PolicyStore(backup)) { throw new AssertionError("unknown schema accepted"); }catch(SQLException expected){checks++;}
        try(Connection inspect=DriverManager.getConnection("jdbc:sqlite:"+file);Statement s=inspect.createStatement();ResultSet r=s.executeQuery("PRAGMA integrity_check")) { check(r.next() && r.getString(1).equals("ok"),"integrity check"); }
        Path loss=dir.resolve("response-loss.db");boolean[] loseCommit={false};
        try(PolicyStore lossStore=new PolicyStore(loss,db->(Connection)Proxy.newProxyInstance(GovernanceTest.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,a)-> {
            try { Object answer=method.invoke(db,a);if(method.getName().equals("commit") && loseCommit[0]) {loseCommit[0]=false;throw new SQLException("injected lost commit response");}return answer; }
            catch(InvocationTargetException e){throw e.getCause();}
        }))) {
            loseCommit[0]=true;try {lossStore.commit(town,0,policy,actor);throw new AssertionError("lost response hidden");}catch(SQLException expected){checks++;}
            check(lossStore.read(town).revision()==1,"lost commit response reloads committed authoritative policy");
            check(!lossStore.uncertain(town),"successful reconciliation does not poison");
        }
        Path rollbackFailure=dir.resolve("rollback-failure.db");boolean[] failRollback={false};int[] unsafeAutoCommit={0},closed={0};
        try(PolicyStore bad=new PolicyStore(rollbackFailure,db->(Connection)Proxy.newProxyInstance(GovernanceTest.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,a)-> {
            if(failRollback[0] && method.getName().equals("rollback"))throw new SQLException("injected rollback failure");
            if(failRollback[0] && method.getName().equals("setAutoCommit") && Boolean.TRUE.equals(a[0]))unsafeAutoCommit[0]++;
            if(failRollback[0] && method.getName().equals("close"))closed[0]++;
            try{return method.invoke(db,a);}catch(InvocationTargetException e){throw e.getCause();}
        }))) {
            bad.commit(town,0,policy,actor);
            try(Connection fault=DriverManager.getConnection("jdbc:sqlite:"+rollbackFailure);Statement s=fault.createStatement()) {s.execute("CREATE TRIGGER reject_audit BEFORE INSERT ON audit_changes BEGIN SELECT RAISE(ABORT,'fault injected'); END");}
            failRollback[0]=true;try {bad.commit(town,1,policy.next(true,Map.of(),Map.of(),Map.of()),actor);throw new AssertionError("rollback failure hidden");}catch(SQLException expected){checks++;}
            check(unsafeAutoCommit[0]==0,"failed rollback never restores autocommit to implicitly commit partial deletions");
            check(closed[0]==1,"failed rollback closes whole connection");check(bad.uncertain(UUID.randomUUID()),"poison applies to all towns");
            try {bad.beginGrant(town,player,"domclaim",false,true,actor);throw new AssertionError("poisoned grant write");}catch(SQLException expected){checks++;}
        }
        try(PolicyStore restored=new PolicyStore(rollbackFailure)) {check(restored.read(town).roles().containsKey(role),"connection close did not commit partial role deletion");check(restored.read(town).revision()==1,"failed rollback old revision retained");}
        Path orphan=dir.resolve("orphan.db");Files.copy(file,orphan);
        try(Connection fault=DriverManager.getConnection("jdbc:sqlite:"+orphan);Statement s=fault.createStatement()) {s.execute("PRAGMA foreign_keys=OFF");s.execute("INSERT INTO role_members VALUES('"+UUID.randomUUID()+"','"+UUID.randomUUID()+"')");}
        try(PolicyStore ignored=new PolicyStore(orphan)) {throw new AssertionError("orphan accepted");}catch(SQLException expected){checks++;}
        Path wrongType=dir.resolve("wrong-type.db");Files.copy(file,wrongType);
        try(Connection fault=DriverManager.getConnection("jdbc:sqlite:"+wrongType);Statement s=fault.createStatement()) {s.execute("UPDATE town_policy SET revision='wrong-type'");}
        try(PolicyStore ignored=new PolicyStore(wrongType)) {throw new AssertionError("dynamic type accepted");}catch(SQLException expected){checks++;}
        System.out.println("PASS GovernanceTest: "+checks+" checks (revision, injected rollback, backup/restore, grants, additive denies, entry exceptions)");
    }
}
