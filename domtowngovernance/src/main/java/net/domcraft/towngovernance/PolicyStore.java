package net.domcraft.towngovernance;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.UnaryOperator;
import static net.domcraft.towngovernance.GovernanceRules.*;

/** SQLite is the only authority for additional policy. No Towny database migration. */
public final class PolicyStore implements AutoCloseable {
    private final Connection db;
    private final Map<UUID,Policy> cache=new HashMap<>();
    private final Set<UUID> uncertain=new HashSet<>();
    private boolean poisoned;
    public record Grant(UUID operation, UUID town, UUID player, String rank, boolean before, boolean expected, UUID actor, long at) {}
    public PolicyStore(Path file) throws Exception { this(file,UnaryOperator.identity()); }
    PolicyStore(Path file,UnaryOperator<Connection> connectionDecorator) throws Exception {
        Files.createDirectories(file.toAbsolutePath().getParent()); Class.forName("org.sqlite.JDBC");
        db=connectionDecorator.apply(DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath()));
        try {
            try(Statement s=db.createStatement()) {
                s.execute("PRAGMA foreign_keys=ON"); s.execute("PRAGMA busy_timeout=1500"); s.execute("PRAGMA synchronous=FULL");
                int version; try(ResultSet r=s.executeQuery("PRAGMA user_version")) { version=r.next()?r.getInt(1):0; }
                if(version!=0 && version!=1) throw new SQLException("Unsupported policy schema "+version);
                if(version==0) {
                    int tables; try(ResultSet r=s.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) { tables=r.next()?r.getInt(1):0; }
                    if(tables!=0) throw new SQLException("Unversioned existing database; refusing migration");
                    db.setAutoCommit(false);
                    s.execute("CREATE TABLE town_policy(town_uuid TEXT PRIMARY KEY,revision INTEGER NOT NULL CHECK(revision>=0),outlaw_entry INTEGER NOT NULL CHECK(outlaw_entry IN(0,1)))");
                    s.execute("CREATE TABLE roles(town_uuid TEXT NOT NULL REFERENCES town_policy(town_uuid),role_uuid TEXT PRIMARY KEY,label TEXT NOT NULL)");
                    s.execute("CREATE TABLE role_members(role_uuid TEXT NOT NULL REFERENCES roles(role_uuid) ON DELETE CASCADE,player_uuid TEXT NOT NULL,PRIMARY KEY(role_uuid,player_uuid))");
                    s.execute("CREATE TABLE filters(town_uuid TEXT NOT NULL REFERENCES town_policy(town_uuid),subject TEXT NOT NULL,mode TEXT NOT NULL,PRIMARY KEY(town_uuid,subject))");
                    s.execute("CREATE TABLE materials(town_uuid TEXT NOT NULL,subject TEXT NOT NULL,material TEXT NOT NULL,PRIMARY KEY(town_uuid,subject,material),FOREIGN KEY(town_uuid,subject) REFERENCES filters(town_uuid,subject) ON DELETE CASCADE)");
                    s.execute("CREATE TABLE denials(town_uuid TEXT NOT NULL REFERENCES town_policy(town_uuid),subject TEXT NOT NULL,action TEXT NOT NULL,PRIMARY KEY(town_uuid,subject,action))");
                    s.execute("CREATE TABLE audit_changes(town_uuid TEXT NOT NULL,revision INTEGER NOT NULL,actor_uuid TEXT NOT NULL,at INTEGER NOT NULL,PRIMARY KEY(town_uuid,revision))");
                    s.execute("CREATE TABLE pending_grants(operation_uuid TEXT PRIMARY KEY,town_uuid TEXT NOT NULL,player_uuid TEXT NOT NULL,rank TEXT NOT NULL,before_state INTEGER NOT NULL,expected_state INTEGER NOT NULL,actor_uuid TEXT NOT NULL,at INTEGER NOT NULL,status TEXT NOT NULL)");
                    s.execute("PRAGMA user_version=1"); db.commit(); db.setAutoCommit(true);
                }
                try(ResultSet r=s.executeQuery("PRAGMA integrity_check")) { if(!r.next() || !"ok".equals(r.getString(1))) throw new SQLException("Policy integrity check failed"); }
                try(ResultSet r=s.executeQuery("PRAGMA foreign_key_check")) { if(r.next()) throw new SQLException("Orphan policy data; refusing initialization"); }
                try(ResultSet r=s.executeQuery("SELECT 1 FROM town_policy WHERE typeof(revision)<>'integer' OR revision<0 OR typeof(outlaw_entry)<>'integer' OR outlaw_entry NOT IN(0,1) LIMIT 1")) { if(r.next()) throw new SQLException("Policy value type mismatch"); }
                try(ResultSet r=s.executeQuery("SELECT 1 FROM pending_grants WHERE typeof(before_state)<>'integer' OR before_state NOT IN(0,1) OR typeof(expected_state)<>'integer' OR expected_state NOT IN(0,1) OR before_state=expected_state OR typeof(at)<>'integer' OR at<0 OR status NOT IN('PENDING','NOT_DISPATCHED','OBSERVED_AFTER_DISPATCH','OBSERVED_ON_START_NOT_ATTRIBUTED') LIMIT 1")) { if(r.next()) throw new SQLException("Grant journal value type mismatch"); }
            }
            // Load and validate all existing rows; malformed saved policy must never become empty defaults.
            List<UUID> towns=new ArrayList<>(); try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT town_uuid FROM town_policy")) { while(r.next()) towns.add(UUID.fromString(r.getString(1))); }
            for(UUID town:towns) cache.put(town,load(town));
        } catch(Exception e) { try { db.close(); } catch(SQLException close) { e.addSuppressed(close); } throw e; }
    }
    public Policy read(UUID town) { return cache.getOrDefault(town,Policy.empty()); }
    public boolean uncertain(UUID town) { return poisoned || uncertain.contains(town); }
    private void healthy() throws SQLException { if(poisoned)throw new SQLException("保存接続を停止しています。管理者の整合確認が必要です"); }
    private void poison(Exception cause) { poisoned=true;try { db.close(); }catch(SQLException close){cause.addSuppressed(close);} }
    private Policy load(UUID town) throws SQLException {
        long revision=0; boolean entry=false; Map<UUID,Role> roles=new LinkedHashMap<>(); Map<String,Filter> filters=new LinkedHashMap<>(); Map<String,Set<Action>> denials=new HashMap<>();
        try(PreparedStatement s=select("SELECT revision,outlaw_entry,typeof(revision),typeof(outlaw_entry) FROM town_policy WHERE town_uuid=?",town);ResultSet r=s.executeQuery()) { if(r.next()) {
            if(!"integer".equals(r.getString(3)) || !"integer".equals(r.getString(4)) || r.getLong(1)<0 || r.getInt(2)<0 || r.getInt(2)>1)throw new SQLException("Policy value type mismatch");
            revision=r.getLong(1); entry=r.getInt(2)==1;
        } }
        try(PreparedStatement s=select("SELECT role_uuid,label FROM roles WHERE town_uuid=?",town);ResultSet r=s.executeQuery()) { while(r.next()) {
            UUID id=UUID.fromString(r.getString(1)); Set<UUID> members=new HashSet<>();
            try(PreparedStatement m=select("SELECT player_uuid FROM role_members WHERE role_uuid=?",id);ResultSet mr=m.executeQuery()) { while(mr.next()) members.add(UUID.fromString(mr.getString(1))); }
            roles.put(id,new Role(id,r.getString(2),members));
        } }
        try(PreparedStatement s=select("SELECT subject,mode FROM filters WHERE town_uuid=?",town);ResultSet r=s.executeQuery()) { while(r.next()) {
            String subject=r.getString(1); Set<String> materials=new HashSet<>();
            try(PreparedStatement m=db.prepareStatement("SELECT material FROM materials WHERE town_uuid=? AND subject=?")) { m.setString(1,town.toString());m.setString(2,subject);try(ResultSet mr=m.executeQuery()) { while(mr.next()) materials.add(mr.getString(1)); } }
            filters.put(subject,new Filter(Mode.valueOf(r.getString(2)),materials));
        } }
        try(PreparedStatement s=select("SELECT subject,action FROM denials WHERE town_uuid=?",town);ResultSet r=s.executeQuery()) { while(r.next()) denials.computeIfAbsent(r.getString(1),k->EnumSet.noneOf(Action.class)).add(Action.valueOf(r.getString(2))); }
        return new Policy(revision,entry,roles,filters,denials);
    }
    private PreparedStatement select(String sql,UUID id) throws SQLException { PreparedStatement s=db.prepareStatement(sql);s.setString(1,id.toString());return s; }
    public void commit(UUID town,long expectedRevision,Policy next,UUID actor) throws SQLException {
        if(uncertain(town)) throw new SQLException("保存結果を照合できません。管理者の確認が必要です");
        if(next.revision()!=expectedRevision+1 || read(town).revision()!=expectedRevision) throw new SQLException("設定が更新されました。画面を開き直してください");
        healthy();
        try { db.setAutoCommit(false); }catch(SQLException e){poison(e);throw e;}
        try {
            execute("INSERT OR IGNORE INTO town_policy VALUES(?,0,0)",town);
            int n; try(PreparedStatement s=db.prepareStatement("UPDATE town_policy SET revision=?,outlaw_entry=? WHERE town_uuid=? AND revision=?")) {
                s.setLong(1,next.revision());s.setBoolean(2,next.outlawEntry());s.setString(3,town.toString());s.setLong(4,expectedRevision);n=s.executeUpdate();
            }
            if(n!=1) throw new SQLException("設定が更新されました。画面を開き直してください");
            execute("DELETE FROM roles WHERE town_uuid=?",town); execute("DELETE FROM filters WHERE town_uuid=?",town);execute("DELETE FROM denials WHERE town_uuid=?",town);
            for(Role role:next.roles().values()) {
                execute("INSERT INTO roles VALUES(?,?,?)",town,role.id(),role.label());
                for(UUID player:role.members()) execute("INSERT INTO role_members VALUES(?,?)",role.id(),player);
            }
            for(var e:next.filters().entrySet()) {
                execute("INSERT INTO filters VALUES(?,?,?)",town,e.getKey(),e.getValue().mode().name());
                for(String material:e.getValue().materials()) execute("INSERT INTO materials VALUES(?,?,?)",town,e.getKey(),material);
            }
            for(var e:next.denials().entrySet()) for(Action action:e.getValue()) execute("INSERT INTO denials VALUES(?,?,?)",town,e.getKey(),action.name());
            execute("INSERT INTO audit_changes VALUES(?,?,?,?)",town,next.revision(),actor,System.currentTimeMillis());
            db.commit(); cache.put(town,next);
        } catch(SQLException|RuntimeException e) {
            try { db.rollback(); }
            catch(SQLException rollback) { e.addSuppressed(rollback);poison(e);throw e; }
            // Restoring autocommit is safe only after rollback was confirmed successful.
            try { db.setAutoCommit(true); }
            catch(SQLException reset) { e.addSuppressed(reset);poison(e);throw e; }
            try { cache.put(town,load(town)); }
            catch(Exception reconciliation) { uncertain.add(town); e.addSuppressed(reconciliation); }
            throw e;
        }
        finally {
            if(!poisoned)try { if(!db.getAutoCommit())db.setAutoCommit(true); }
            catch(SQLException e) { poison(e);throw e; }
        }
    }
    private void execute(String sql,Object... args) throws SQLException { try(PreparedStatement s=db.prepareStatement(sql)) { for(int i=0;i<args.length;i++) s.setObject(i+1,args[i] instanceof UUID?args[i].toString():args[i]);s.executeUpdate(); } }
    public Grant beginGrant(UUID town,UUID player,String rank,boolean before,boolean expected,UUID actor) throws SQLException {
        healthy();
        for(Grant g:pending()) if(g.town().equals(town) && g.player().equals(player) && g.rank().equals(rank)) throw new SQLException("この委任は照合待ちです。自動再実行しません");
        Grant g=new Grant(UUID.randomUUID(),town,player,rank,before,expected,actor,System.currentTimeMillis());
        execute("INSERT INTO pending_grants VALUES(?,?,?,?,?,?,?,?,?)",g.operation(),town,player,rank,before?1:0,expected?1:0,actor,g.at(),"PENDING");return g;
    }
    public List<Grant> pending() throws SQLException {
        healthy();
        List<Grant> grants=new ArrayList<>();
        try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT operation_uuid,town_uuid,player_uuid,rank,before_state,expected_state,actor_uuid,at FROM pending_grants WHERE status='PENDING'")) {
            while(r.next()) grants.add(new Grant(UUID.fromString(r.getString(1)),UUID.fromString(r.getString(2)),UUID.fromString(r.getString(3)),r.getString(4),r.getBoolean(5),r.getBoolean(6),UUID.fromString(r.getString(7)),r.getLong(8)));
        }return grants;
    }
    public void resolve(Grant grant,String status) throws SQLException { healthy();execute("UPDATE pending_grants SET status=? WHERE operation_uuid=? AND status='PENDING'",status,grant.operation()); }
    public void close() throws SQLException { db.close(); }
}
