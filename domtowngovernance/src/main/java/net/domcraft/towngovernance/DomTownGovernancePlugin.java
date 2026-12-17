package net.domcraft.towngovernance;

import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.object.*;
import com.palmergames.bukkit.towny.event.actions.*;
import com.palmergames.bukkit.towny.utils.PlayerCacheUtil;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import io.papermc.paper.entity.TeleportFlag;
import org.bukkit.util.Vector;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.*;
import static net.domcraft.towngovernance.GovernanceRules.*;

/** Town-scoped additive protection. All native mutations run as the initiating player. */
public final class DomTownGovernancePlugin extends JavaPlugin implements Listener,CommandExecutor {
    private static final String TOWNY_SHA="c8d7d59984eaf2606fce4192e860f7f969f3384e5a51b26b97225efbbe747c70";
    private static final String GUI_SHA="cfbd8de6f6a1e9622ae93da16dd64ead2214a0e5fd73f0ad7a7fddd06b744d5a";
    private static final String SIEGE_SHA="a63fb4ffbcea3178a5645c14613f7f8c34f91a55c9fc8050e779ccc0428b9a4f";
    private static final List<String> SUBJECTS=List.of("resident","nation","ally","outsider","trust","outlaw");
    private static final List<String> SUBJECT_NAMES=List.of("住民","同国","同盟","外部","trust","無法者");
    private static final List<String> ACTION_NAMES=List.of("建築","破壊","スイッチ","アイテム使用");
    private static final List<String> RANKS=List.of("domclaim","domplot","domperm");
    private static final List<String> CAPABILITIES=List.of("領土取得","町所有区画の管理","町権限設定");
    private NamespacedKey actionKey,nonceKey;
    private PolicyStore store;
    private boolean guiSupported,warSupported;
    private Method siegeActive,siegeZone;
    private final Map<UUID,Menu> menus=new HashMap<>();
    private final Map<UUID,Input> inputs=new ConcurrentHashMap<>();
    private final Map<UUID,Long> warnings=new HashMap<>();
    private final Set<String> logged=new HashSet<>();
    private final Map<UUID,Location> safeFeet=new HashMap<>();
    private final Set<UUID> vehicleReturns=new HashSet<>();
    private final Map<UUID,UUID> stranded=new HashMap<>();
    private final Map<UUID,Long> transferGenerations=new HashMap<>();
    private static final class Menu implements InventoryHolder {
        final UUID owner,nonce=UUID.randomUUID(); final Map<Integer,Runnable> actions=new HashMap<>();
        Inventory inventory; boolean consumed;
        Menu(UUID owner) { this.owner=owner; }
        public Inventory getInventory() { return inventory; }
    }
    private record Input(UUID town,long revision,long expiry,Consumer<String> action) {}
    @Override public void onEnable() {
        saveDefaultConfig();
        if(!matches(getServer().getPluginManager().getPlugin("Towny"),"0.103.2.0",TOWNY_SHA)) {
            getLogger().severe("Towny版/SHAが未対応です。追加保護を開始しません");getServer().getPluginManager().disablePlugin(this);return;
        }
        try {
            store=new PolicyStore(getDataFolder().toPath().resolve("policies.db"));
            for(Town town:TownyAPI.getInstance().getTowns()) validateMaterials(store.read(town.getUUID()));
        } catch(Exception e) {
            getLogger().severe("保存データを確認できません。新規設定で置き換えません: "+e.getClass().getSimpleName());
            getServer().getPluginManager().disablePlugin(this);return;
        }
        actionKey=new NamespacedKey(this,"action");nonceKey=new NamespacedKey(this,"nonce");
        guiSupported=matches(getServer().getPluginManager().getPlugin("TownyGUI"),"0.1.1",GUI_SHA);
        Plugin siege=getServer().getPluginManager().getPlugin("SiegeWar");
        warSupported=siege==null;
        if(siege!=null && matches(siege,"3.6.1",SIEGE_SHA)) try {
            Class<?> api=Class.forName("com.gmail.goosius.siegewar.SiegeWarAPI",true,siege.getClass().getClassLoader());
            siegeActive=api.getMethod("hasActiveSiege",Town.class);siegeZone=api.getMethod("isLocationInActiveSiegeZone",Location.class);warSupported=true;
        } catch(ReflectiveOperationException e) { warn("戦争APIが未対応です。追加制限は一時停止、入域拒否ONを禁止します"); }
        if(!warSupported) warn("SiegeWar版/SHAが未対応です。追加制限は一時停止、入域拒否ONを禁止します");
        getServer().getPluginManager().registerEvents(this,this);
        Objects.requireNonNull(getCommand("domtowngui")).setExecutor(this);
        for(Player p:Bukkit.getOnlinePlayers())rememberSafe(p,p.getLocation());
        reconcileGrants();
    }
    @Override public void onDisable() {
        for(UUID id:new ArrayList<>(menus.keySet())) { Player p=Bukkit.getPlayer(id);if(p!=null && p.getOpenInventory().getTopInventory().getHolder() instanceof Menu)p.closeInventory(); }
        menus.clear();inputs.clear();warnings.clear();safeFeet.clear();vehicleReturns.clear();stranded.clear();
        if(store!=null) try { store.close(); } catch(SQLException e) { getLogger().severe("保存DBのcloseに失敗しました"); }
    }
    private boolean matches(Plugin plugin,String version,String hash) {
        if(plugin==null || !plugin.isEnabled() || !version.equals(plugin.getDescription().getVersion())) return false;
        try {
            Path file=Path.of(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
            if(file.getParent()!=null && ".paper-remapped".equals(file.getParent().getFileName().toString()))file=plugin.getDataFolder().toPath().getParent().resolve(file.getFileName());
            try(var in=Files.newInputStream(file)) { MessageDigest digest=MessageDigest.getInstance("SHA-256");byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)digest.update(b,0,n);return hash.equals(HexFormat.of().formatHex(digest.digest())); }
        } catch(Exception e) { warn("依存JAR照合失敗: "+plugin.getName());return false; }
    }
    private void warn(String message) { if(logged.add(message))getLogger().warning(message); }
    private Town town(Player p) { return TownyAPI.getInstance().getTown(p); }
    private Resident resident(Player p) { return TownyAPI.getInstance().getResident(p); }
    private boolean member(Player p,UUID id) { Town t=town(p);return t!=null && t.getUUID().equals(id); }
    private boolean mayor(Player p,UUID id) { Town t=TownyAPI.getInstance().getTown(id);Resident r=resident(p);return t!=null && r!=null && member(p,id) && t.isMayor(r); }
    private boolean edit(Player p,UUID id) { Resident r=resident(p);return member(p,id) && (mayor(p,id) || (r!=null && r.hasTownRank("domperm"))); }
    private boolean war(Town t,Location loc) {
        if(!warSupported)return true;
        Plugin siege=getServer().getPluginManager().getPlugin("SiegeWar");
        if(siegeActive==null) {
            if(siege!=null) { warSupported=false;warn("起動後に戦争pluginが変更されました。追加制限を停止しました");return true; }
            return false;
        }
        if(siege==null || !siege.isEnabled()) { warSupported=false;warn("戦争pluginが停止しました。追加制限を停止しました");return true; }
        try { return (Boolean)siegeActive.invoke(null,t) || (Boolean)siegeZone.invoke(null,loc); }
        catch(ReflectiveOperationException|RuntimeException e) { warSupported=false;warn("戦争API判定失敗。追加制限を停止しました");return true; }
    }
    private boolean bypass(Player p) { return p.hasPermission("domtowngovernance.bypass"); }
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args) {
        if(!(sender instanceof Player p)) { sender.sendMessage("ゲーム内で利用してください");return true; }
        if(!p.hasPermission("domtowngovernance.use")) { p.sendMessage("権限がありません");return true; }
        inputs.remove(p.getUniqueId());overview(p,false);return true;
    }
    private Menu menu(Player p,int size,String title) { Menu m=new Menu(p.getUniqueId());m.inventory=Bukkit.createInventory(m,size,title);return m; }
    private ItemStack item(Menu m,String name,Material type,List<String> lore) {
        ItemStack item=new ItemStack(type);ItemMeta meta=item.getItemMeta();meta.setDisplayName(ChatColor.AQUA+name);meta.setLore(lore.stream().map(x->ChatColor.GRAY+x).toList());
        meta.getPersistentDataContainer().set(actionKey,PersistentDataType.STRING,"menu");meta.getPersistentDataContainer().set(nonceKey,PersistentDataType.STRING,m.nonce.toString());item.setItemMeta(meta);return item;
    }
    private void button(Menu m,int slot,String name,Material type,List<String> lore,Runnable action) { m.inventory.setItem(slot,item(m,name,type,lore));if(action!=null)m.actions.put(slot,action); }
    private void show(Player p,Menu m) { p.openInventory(m.inventory);menus.put(p.getUniqueId(),m); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void opened(InventoryOpenEvent event) {
        if(!(event.getPlayer() instanceof Player p) || !guiSupported || !getConfig().getBoolean("townygui-integration",true))return;
        Inventory inv=event.getInventory();InventoryHolder holder=inv.getHolder();Plugin gui=getServer().getPluginManager().getPlugin("TownyGUI");
        if(holder==null || gui==null || holder.getClass().getClassLoader()!=gui.getClass().getClassLoader() || !holder.getClass().getName().equals("jp.kouki.townygui.gui.MenuHolder"))return;
        try {
            Object ctx=holder.getClass().getMethod("context").invoke(holder);Object kind=ctx.getClass().getMethod("type").invoke(ctx);
            if(!((Enum<?>)kind).name().equals("MAIN") || inv.getSize()!=45)return;
            int slot=getConfig().getInt("main-governance-slot",29);if(slot<0 || slot>=45) { warn("権限GUI入口枠が範囲外です");return; }
            ItemStack old=inv.getItem(slot);
            if(old!=null && !old.getType().isAir() && !(old.getType().name().endsWith("STAINED_GLASS_PANE") && old.getItemMeta().getPersistentDataContainer().isEmpty())) { warn("権限GUI入口枠が競合しています。/domtownguiを使用してください");return; }
            Menu m=new Menu(p.getUniqueId());m.inventory=inv;button(m,slot,"町の権限・役職",Material.WRITABLE_BOOK,List.of("現在値・追加制限・個別委任"),()->overview(p,false));menus.put(p.getUniqueId(),m);
        } catch(ReflectiveOperationException|ClassCastException e) { warn("TownyGUI公開Holder非対応。/domtownguiを使用してください"); }
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void clicked(InventoryClickEvent event) {
        if(!(event.getWhoClicked() instanceof Player p))return;
        Inventory top=event.getView().getTopInventory();Menu m=menus.get(p.getUniqueId());
        if(top.getHolder() instanceof Menu)event.setCancelled(true);
        if(m==null || m.inventory!=top || !m.owner.equals(p.getUniqueId()) || event.getRawSlot()<0 || event.getRawSlot()>=top.getSize())return;
        ItemStack clicked=top.getItem(event.getRawSlot());
        if(clicked==null || !clicked.hasItemMeta() || !m.nonce.toString().equals(clicked.getItemMeta().getPersistentDataContainer().get(nonceKey,PersistentDataType.STRING)))return;
        event.setCancelled(true);
        if(event.getClick()!=ClickType.LEFT && event.getClick()!=ClickType.RIGHT)return;
        Runnable action=m.actions.get(event.getRawSlot());if(action==null || m.consumed || !p.hasPermission("domtowngovernance.use"))return;
        m.consumed=true;Bukkit.getScheduler().runTask(this,()-> { if(p.isOnline() && menus.get(p.getUniqueId())==m && p.getOpenInventory().getTopInventory()==top)action.run(); });
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void dragged(InventoryDragEvent event) { if(event.getView().getTopInventory().getHolder() instanceof Menu)event.setCancelled(true); }
    @EventHandler public void closed(InventoryCloseEvent event) { Menu m=menus.get(event.getPlayer().getUniqueId());if(m!=null && m.inventory==event.getInventory())menus.remove(event.getPlayer().getUniqueId()); }
    private String yes(boolean value) { return value?"許可":"拒否"; }
    private void overview(Player p,boolean plot) {
        Town t=town(p);if(t==null) { p.sendMessage("町に所属していません");return; }
        UUID id=t.getUUID();TownBlock block=TownyAPI.getInstance().getTownBlock(p.getLocation());
        if(plot && (block==null || !t.equals(block.getTownOrNull()))) { p.sendMessage("自町の区画内で開いてください");return; }
        Policy policy=store.read(id);TownyPermission nativePerm=plot?block.getPermissions():t.getPermissions();
        Menu m=menu(p,54,plot?"現在区画の権限":"町全体の権限");
        String source=plot?(block.isChanged()?"区画独自値":"基準: "+(block.hasResident()?"所有住民":"町")+"（区画保存値）"):"町の保存値";
        for(int row=0;row<4;row++)for(int col=0;col<4;col++) {
            var level=TownyPermission.PermLevel.values()[row];var nativeAction=TownyPermission.ActionType.values()[col];boolean value=nativePerm.getPerm(level,nativeAction);
            String actionToken=nativeAction.getCommonName().toLowerCase(Locale.ROOT);String levelToken=level.toString().toLowerCase(Locale.ROOT);
            // Towny's resident permission token accepts 'resident'; on personal plots it represents friends.
            if(plot && block.hasResident() && row==0)levelToken="friend";
            String command="set perm "+levelToken+" "+actionToken+" "+(value?"off":"on");WorldCoord coord=plot?block.getWorldCoord():null;
            List<String> lore=new ArrayList<>(List.of("保存値: "+yes(value),"継承元: "+source,"実効値: 保存値＋trust/個人設定/他保護","拒否時は既存保護を優先","クリック: 正規Townyで反転"));
            if(plot && row==0 && block.hasResident())lore.add("個人所有地の住民欄は友人(friend)基準");
            button(m,9+row*9+col,SUBJECT_NAMES.get(row)+" / "+ACTION_NAMES.get(col),value?Material.LIME_DYE:Material.RED_DYE,lore,
                    ()->nativePermission(p,id,coord,command,value,level,nativeAction,plot));
        }
        Resident r=resident(p);boolean townTrust=r!=null && t.hasTrustedResident(r),plotTrust=block!=null && r!=null && block.hasTrustedResident(r);
        button(m,14,"trust・個人設定",Material.NAME_TAG,List.of("町trust: "+townTrust,"現在区画trust: "+plotTrust,"区画trustを町全体へ拡張しません","個人override: "+(block!=null && r!=null && block.getPermissionOverride(r)!=null),"無法者: "+(r!=null && t.hasOutlaw(r))),()->relations(p,id,false,0));
        button(m,23,"役職・所属者・委任",Material.PLAYER_HEAD,List.of("町長: "+t.getMayor().getName(),"独自役職: "+policy.roles().size()+"/5","役職名はGUIで表示","国: "+(t.getNationOrNull()==null?"未所属":t.getNationOrNull().getName())),()->roles(p,id));
        button(m,32,"追加アイテム制限",Material.HOPPER,List.of("Townyの拒否は解除しません","住民の全許可は追加制限解除","戦争連携: "+(warSupported?"対応":"未対応・追加制限停止")),()->subjects(p,id));
        boolean suspended=war(t,p.getLocation());
        String entryState=!policy.outlawEntry()?"OFF":!getConfig().getBoolean("entry-enable-after-runtime-verification",false)?"実機検証待ちで停止中":suspended?(warSupported?"包囲中につき停止中":"連携未確認につき停止中"):"ON";
        button(m,41,"無法者の入域拒否",policy.outlawEntry()?Material.RED_WOOL:Material.GRAY_WOOL,List.of("保存値: "+(policy.outlawEntry()?"ON":"OFF"),"実効値: "+entryState,"初期OFF / 町のclaim済み領域のみ","戦争・投獄・管理TPは正規処理優先","有効化は管理者の実機検証後"),()->entryToggle(p,id,policy));
        button(m,45,plot?"町全体へ":"現在の区画へ",Material.MAP,List.of(),()->overview(p,!plot));
        button(m,49,"戻る",Material.OAK_DOOR,List.of(),()->back(p));button(m,50,"更新",Material.CLOCK,List.of(),()->overview(p,plot));
        if(plot && block!=null) {
            Material held=p.getInventory().getItemInMainHand().getType();List<String> live=new ArrayList<>(List.of("本人/現在地/持っているMaterial: "+held));
            for(var a:TownyPermission.ActionType.values())live.add(a.getCommonName()+": Towny参考判定 "+yes(PlayerCacheUtil.getCachePermission(p,p.getLocation(),held,a)));
            live.add("他pluginの最終拒否は操作時に判定");button(m,51,"本人のTowny参考判定",Material.COMPASS,live,null);
        }
        show(p,m);
    }
    private void nativePermission(Player p,UUID id,WorldCoord coord,String command,boolean before,TownyPermission.PermLevel level,TownyPermission.ActionType action,boolean plot) {
        if(!member(p,id)) { p.sendMessage("町の所属が変わりました");return; }
        Town t=TownyAPI.getInstance().getTown(id);TownBlock b=plot?TownyAPI.getInstance().getTownBlock(p.getLocation()):null;
        if(plot && (b==null || !coord.equals(b.getWorldCoord()) || !t.equals(b.getTownOrNull()))) { p.sendMessage("対象の区画が変わりました。開き直してください");return; }
        if(!plot && !edit(p,id)) { p.sendMessage("町長または権限設定の委任が必要です");overview(p,false);return; }
        TownyPermission current=plot?b.getPermissions():t.getPermissions();if(current.getPerm(level,action)!=before) { p.sendMessage("設定が更新されました。開き直してください");overview(p,plot);return; }
        String base=plot?"plot":"town";if(!nativeCommand(p,base,command))return;
        Bukkit.getScheduler().runTaskLater(this,()-> { if(!p.isOnline() || !member(p,id))return;
            Town now=TownyAPI.getInstance().getTown(id);TownBlock actual=plot?TownyAPI.getInstance().getTownBlock(coord):null;
            if(plot && (actual==null || !now.equals(actual.getTownOrNull())))return;
            boolean saved=(plot?actual.getPermissions():now.getPermissions()).getPerm(level,action);
            p.sendMessage(saved==!before?"Townyの変更後の値を確認しました":"Townyの値は変わっていません。権限・正規確認の結果をご確認ください");overview(p,plot);
        },2L);
    }
    private boolean nativeCommand(Player p,String name,String suffix) {
        PluginCommand command=getServer().getPluginCommand("towny:"+name);
        if(command==null || !command.getPlugin().getName().equals("Towny")) { p.sendMessage("正規Townyコマンドを確認できません");return false; }
        p.closeInventory();p.performCommand("towny:"+name+" "+suffix);return true;
    }
    private void subjects(Player p,UUID id) {
        if(!member(p,id))return;Policy policy=store.read(id);Menu m=menu(p,27,"追加制限の対象");
        int i=0;for(String subject:SUBJECTS) { String s=subject;button(m,i++,subjectName(s,policy),Material.HOPPER,List.of("追加アイテム: "+modeName(policy.filter(s).mode())),()->filterMenu(p,id,s)); }
        for(Role role:sortedRoles(policy)) { String s="role:"+role.id();button(m,9+i++,role.label(),Material.NAME_TAG,List.of("役職の追加制限"),()->filterMenu(p,id,s)); }
        button(m,22,"町の画面へ",Material.OAK_DOOR,List.of(),()->overview(p,false));show(p,m);
    }
    private String modeName(Mode mode) { return switch(mode) { case OFF->"追加制限なし";case ALLOW->"許可リスト";case DENY->"拒否リスト";case ALL_DENY->"全禁止"; }; }
    private String subjectName(String subject,Policy p) { int i=SUBJECTS.indexOf(subject);return i>=0?SUBJECT_NAMES.get(i):p.roles().get(UUID.fromString(subject.substring(5))).label(); }
    private void filterMenu(Player p,UUID id,String subject) {
        if(!member(p,id))return;Policy policy=store.read(id);
        if(subject.startsWith("role:") && !policy.roles().containsKey(UUID.fromString(subject.substring(5)))) { subjects(p,id);return; }
        Filter filter=policy.filter(subject);Menu m=menu(p,54,"追加制限: "+subjectName(subject,policy));
        for(int i=0;i<4;i++) { Mode mode=Mode.values()[i];button(m,i,modeName(mode)+(filter.mode()==mode?" ✓":""),Material.PAPER,List.of("町長/権限設定委任が変更可能","既存保護の拒否は維持"),()->update(p,id,policy,q->{Map<String,Filter> fs=new HashMap<>(q.filters());fs.put(subject,new Filter(mode,filter.materials()));return q.next(q.outlawEntry(),q.roles(),fs,q.denials());},()->filterMenu(p,id,subject),false)); }
        int i=9;for(String material:new TreeSet<>(filter.materials())) { Material mat=Material.valueOf(material);button(m,i++,material,mat.isItem()?mat:Material.PAPER,List.of("クリックで登録を削除"),()->material(p,id,subject,policy,material,false)); }
        button(m,42,"手に持つアイテムを追加",Material.CHEST,List.of("メインハンドのMaterialを登録","上限32種類 / 所持品は消費しません"),()-> { Material held=p.getInventory().getItemInMainHand().getType();if(held.isAir()) { p.sendMessage("アイテムを手に持ってください");filterMenu(p,id,subject); }else material(p,id,subject,policy,held.name(),true); });
        button(m,43,"住民の全アイテム許可",Material.LIME_WOOL,List.of("住民の追加リスト制限を解除","役職/trust/無法者の別制限は維持","Townyの拒否は解除しません"),()-> { if(!subject.equals("resident")) { p.sendMessage("住民の対象画面で選択してください");filterMenu(p,id,subject);return; }update(p,id,policy,q->{Map<String,Filter> fs=new HashMap<>(q.filters());fs.remove(subject);Map<String,Set<Action>> ds=new HashMap<>(q.denials());Set<Action> deny=new HashSet<>(ds.getOrDefault(subject,Set.of()));deny.remove(Action.ITEM_USE);ds.put(subject,deny);return q.next(q.outlawEntry(),q.roles(),fs,ds);},()->filterMenu(p,id,subject),false); });
        for(int col=0;col<4;col++) { Action a=Action.values()[col];boolean denied=policy.denials().getOrDefault(subject,Set.of()).contains(a);button(m,45+col,ACTION_NAMES.get(col)+": "+(denied?"追加拒否":"追加拒否なし"),denied?Material.RED_DYE:Material.GRAY_DYE,List.of("追加制限だけを変更します"),()->update(p,id,policy,q->{Map<String,Set<Action>> ds=new HashMap<>(q.denials());Set<Action> set=new HashSet<>(ds.getOrDefault(subject,Set.of()));if(!set.add(a))set.remove(a);ds.put(subject,set);return q.next(q.outlawEntry(),q.roles(),q.filters(),ds);},()->filterMenu(p,id,subject),false)); }
        button(m,49,"戻る",Material.OAK_DOOR,List.of(),()->subjects(p,id));button(m,50,"更新",Material.CLOCK,List.of(),()->filterMenu(p,id,subject));show(p,m);
    }
    private void material(Player p,UUID id,String subject,Policy policy,String name,boolean add) {
        update(p,id,policy,q->{Map<String,Filter> fs=new HashMap<>(q.filters());Filter f=q.filter(subject);Set<String> set=new HashSet<>(f.materials());if(add)set.add(name);else set.remove(name);fs.put(subject,new Filter(f.mode(),set));return q.next(q.outlawEntry(),q.roles(),fs,q.denials());},()->filterMenu(p,id,subject),false);
    }
    private boolean update(Player p,UUID id,Policy expected,UnaryOperator<Policy> mutate,Runnable refresh,boolean mayorOnly) {
        if(!(mayorOnly?mayor(p,id):edit(p,id))) { p.sendMessage(mayorOnly?"町長だけが変更できます":"町長または権限設定の委任が必要です");refresh.run();return false; }
        try { if(store.read(id).revision()!=expected.revision())throw new SQLException("設定が更新されました。画面を開き直してください");Policy next=mutate.apply(expected);validateMaterials(next);store.commit(id,expected.revision(),next,p.getUniqueId());p.sendMessage("追加設定を保存しました");refresh.run();return true; }
        catch(SQLException|IllegalArgumentException e) { p.sendMessage("保存処理でエラーが発生しました。最新表示を確認してください: "+e.getMessage());getLogger().warning("Policy save failed: town="+id+" revision="+expected.revision()+" class="+e.getClass().getSimpleName());refresh.run();return false; }
    }
    private void validateMaterials(Policy policy) { for(Filter f:policy.filters().values())for(String m:f.materials())if(Material.matchMaterial(m)==null || Material.valueOf(m).isAir())throw new IllegalArgumentException("登録Materialが不正です"); }
    private List<Role> sortedRoles(Policy policy) { return policy.roles().values().stream().sorted(Comparator.comparing(Role::label).thenComparing(Role::id)).toList(); }
    private void roles(Player p,UUID id) {
        if(!member(p,id))return;Policy policy=store.read(id);Menu m=menu(p,27,"町の役職");int slot=0;
        for(Role role:sortedRoles(policy))button(m,slot++,role.label(),Material.NAME_TAG,List.of("所属: "+role.members().stream().filter(u->TownyAPI.getInstance().getTown(id).hasResident(u)).count()+"人","クリック: 改名/所属/追加制限"),()->role(p,id,role.id()));
        button(m,18,"役職を作成",Material.WRITABLE_BOOK,List.of("5種類まで / 表示名16文字","作成・改名・委任は町長のみ"),()->input(p,id,policy,s->update(p,id,policy,q->{Map<UUID,Role> rs=new HashMap<>(q.roles());UUID roleId=UUID.randomUUID();rs.put(roleId,new Role(roleId,s,Set.of()));return q.next(q.outlawEntry(),rs,q.filters(),q.denials());},()->roles(p,id),true)));
        button(m,20,"所属者と3つの委任",Material.PLAYER_HEAD,List.of("自町の住民だけ","役職の所属と委任は独立"),()->members(p,id,null,0));
        button(m,22,"戻る",Material.OAK_DOOR,List.of(),()->overview(p,false));show(p,m);
    }
    private void role(Player p,UUID id,UUID roleId) {
        if(!member(p,id))return;Policy policy=store.read(id);Role role=policy.roles().get(roleId);if(role==null){roles(p,id);return;}
        Menu m=menu(p,27,"役職: "+role.label());
        button(m,10,"表示名を変更",Material.WRITABLE_BOOK,List.of("装飾なしの16 Unicode文字"),()->input(p,id,policy,s->update(p,id,policy,q->{Map<UUID,Role> rs=new HashMap<>(q.roles());rs.put(roleId,new Role(roleId,s,role.members()));return q.next(q.outlawEntry(),rs,q.filters(),q.denials());},()->role(p,id,roleId),true)));
        button(m,12,"所属者を管理",Material.PLAYER_HEAD,List.of(),()->members(p,id,roleId,0));
        button(m,14,"役職の追加制限",Material.HOPPER,List.of("町内の所属住民に適用"),()->filterMenu(p,id,"role:"+roleId));
        button(m,16,"役職を削除",Material.BARRIER,List.of("所属と追加制限を削除","3つの委任は変更しません"),()->confirm(p,"役職の削除確認",()->update(p,id,policy,q->{Map<UUID,Role> rs=new HashMap<>(q.roles());rs.remove(roleId);Map<String,Filter> fs=new HashMap<>(q.filters());fs.remove("role:"+roleId);Map<String,Set<Action>> ds=new HashMap<>(q.denials());ds.remove("role:"+roleId);return q.next(q.outlawEntry(),rs,fs,ds);},()->roles(p,id),true),()->role(p,id,roleId)));
        button(m,22,"戻る",Material.OAK_DOOR,List.of(),()->roles(p,id));show(p,m);
    }
    private void input(Player p,UUID id,Policy policy,Consumer<String> callback) {
        input(p,id,policy,callback,"役職名を入力してください（1～16文字）");
    }
    private void input(Player p,UUID id,Policy policy,Consumer<String> callback,String prompt) {
        if(!mayor(p,id)) { p.sendMessage("町長だけが変更できます");roles(p,id);return; }
        p.closeInventory();Input in=new Input(id,policy.revision(),System.currentTimeMillis()+60000,callback);inputs.put(p.getUniqueId(),in);p.sendMessage(prompt+"。取消は cancel。60秒で期限切れ");
    }
    @EventHandler(priority=EventPriority.LOWEST) public void chat(AsyncPlayerChatEvent event) {
        UUID actor=event.getPlayer().getUniqueId();Input in=inputs.remove(actor);if(in==null)return;event.setCancelled(true);String text=event.getMessage();
        Bukkit.getScheduler().runTask(this,()-> { Player p=Bukkit.getPlayer(actor);if(p==null)return;
            if(in.expiry()<System.currentTimeMillis() || !mayor(p,in.town()) || store.read(in.town()).revision()!=in.revision()) { p.sendMessage("入力期限・所属・権限・設定が変わりました。開き直してください");return; }
            if(text.equalsIgnoreCase("cancel")) { roles(p,in.town());return; }
            try { in.action().accept(GovernanceRules.label(text)); }catch(IllegalArgumentException e){p.sendMessage(e.getMessage());roles(p,in.town());}
        });
    }
    private void members(Player p,UUID id,UUID roleId,int requested) {
        if(!member(p,id))return;Town t=TownyAPI.getInstance().getTown(id);Policy policy=store.read(id);Role role=roleId==null?null:policy.roles().get(roleId);if(roleId!=null && role==null){roles(p,id);return;}
        List<Resident> list=t.getResidents().stream().sorted(Comparator.comparing(Resident::getName)).toList();int page=Math.max(0,Math.min(requested,Math.max(0,(list.size()-1)/45)));Menu m=menu(p,54,"所属者 "+(page+1));
        for(int i=page*45;i<Math.min(list.size(),(page+1)*45);i++) {
            Resident r=list.get(i);UUID actor=r.getUUID();List<String> lore=new ArrayList<>(List.of("役職: "+String.join("、",sortedRoles(policy).stream().filter(x->x.members().contains(actor)).map(Role::label).toList())));
            for(int c=0;c<3;c++)lore.add(CAPABILITIES.get(c)+": "+r.hasTownRank(RANKS.get(c)));
            if(role!=null)lore.add("クリック: この役職の所属を切替");else lore.add("クリック: 個別委任・trust・無法者");
            button(m,i-page*45,r.getName(),Material.PLAYER_HEAD,lore,role==null?()->person(p,id,actor):()->update(p,id,policy,q->{
                Resident current=TownyAPI.getInstance().getResident(actor);Town currentTown=TownyAPI.getInstance().getTown(id);if(current==null || !currentTown.hasResident(current))throw new IllegalArgumentException("所属者が町を移動しました");
                Set<UUID> ms=new HashSet<>(role.members());if(!ms.add(actor))ms.remove(actor);Map<UUID,Role> rs=new HashMap<>(q.roles());rs.put(roleId,new Role(roleId,role.label(),ms));return q.next(q.outlawEntry(),rs,q.filters(),q.denials());
            },()->members(p,id,roleId,page),true));
        }
        if(page>0)button(m,45,"前",Material.ARROW,List.of(),()->members(p,id,roleId,page-1));if((page+1)*45<list.size())button(m,53,"次",Material.ARROW,List.of(),()->members(p,id,roleId,page+1));
        button(m,49,"戻る",Material.OAK_DOOR,List.of(),()->roles(p,id));button(m,50,"更新",Material.CLOCK,List.of(),()->members(p,id,roleId,page));show(p,m);
    }
    private void person(Player p,UUID id,UUID playerId) {
        Town t=TownyAPI.getInstance().getTown(id);Resident r=TownyAPI.getInstance().getResident(playerId);if(!member(p,id) || r==null || !t.hasResident(r)){roles(p,id);return;}
        Menu m=menu(p,27,r.getName()+" の管理");
        for(int i=0;i<3;i++) { String rank=RANKS.get(i);boolean before=r.hasTownRank(rank);button(m,10+i*2,CAPABILITIES.get(i)+": "+(before?"委任中":"未委任"),before?Material.LIME_WOOL:Material.GRAY_WOOL,List.of("町長だけが付与・取消可能","正規Towny rank: "+rank,"所持品・出金・役職委任権限なし"),()->confirm(p,"委任の変更確認",()->grant(p,id,playerId,rank,before),()->person(p,id,playerId))); }
        button(m,18,"町trust: "+t.hasTrustedResident(r),Material.NAME_TAG,List.of("正規Towny trustを変更"),()->relation(p,id,playerId,false));
        button(m,20,"無法者: "+t.hasOutlaw(r),Material.IRON_BARS,List.of("正規Towny outlawを変更"),()->relation(p,id,playerId,true));
        button(m,22,"戻る",Material.OAK_DOOR,List.of(),()->members(p,id,null,0));show(p,m);
    }
    private void grant(Player p,UUID id,UUID target,String rank,boolean before) {
        if(!mayor(p,id) || !RANKS.contains(rank)) { p.sendMessage("町長だけが委任できます");return; }
        Resident r=TownyAPI.getInstance().getResident(target);Town t=TownyAPI.getInstance().getTown(id);
        if(r==null || !t.hasResident(r) || r.hasTownRank(rank)!=before || !safeName(r.getName())) { p.sendMessage("所属者または委任が変わりました。開き直してください");return; }
        try {
            PolicyStore.Grant operation=store.beginGrant(id,target,rank,before,!before,p.getUniqueId());
            if(!nativeCommand(p,"town","rank "+(before?"remove":"add")+" "+r.getName()+" "+rank)) { store.resolve(operation,"NOT_DISPATCHED");return; }
            Bukkit.getScheduler().runTaskLater(this,()-> { try {
                Resident live=TownyAPI.getInstance().getResident(target);Town liveTown=TownyAPI.getInstance().getTown(id);
                if(live!=null && liveTown!=null && liveTown.hasResident(live) && live.hasTownRank(rank)==operation.expected()) { store.resolve(operation,"OBSERVED_AFTER_DISPATCH");if(p.isOnline())p.sendMessage("Townyの委任状態を照合しました"); }
                else if(p.isOnline())p.sendMessage("委任結果を照合待ちとして記録しました。自動再実行しません");
                if(p.isOnline() && member(p,id))person(p,id,target);
            } catch(SQLException e) { getLogger().severe("委任結果の保存失敗。自動再実行しません"); } },2L);
        } catch(SQLException e) { p.sendMessage("委任を実行しません: "+e.getMessage()); }
    }
    private void reconcileGrants() {
        try { for(PolicyStore.Grant g:store.pending()) {
            Resident live=TownyAPI.getInstance().getResident(g.player());Town t=TownyAPI.getInstance().getTown(g.town());
            if(live!=null && t!=null && t.hasResident(live) && live.hasTownRank(g.rank())==g.expected()) {
                store.resolve(g,"OBSERVED_ON_START_NOT_ATTRIBUTED");getLogger().warning("未完了委任の現状態が期待値と一致: operation="+g.operation()+"。実行成功とは帰属せず照合のみ記録");
            } else getLogger().warning("委任は管理者の照合待ち: operation="+g.operation()+"。自動再実行しません");
        } }catch(SQLException e){getLogger().severe("未完了委任の照合失敗。自動再実行しません");}
    }
    private boolean safeName(String value) { return value.matches("[A-Za-z0-9_\\-]{1,32}"); }
    private void relation(Player p,UUID id,UUID target,boolean outlaw) {
        if(!mayor(p,id)) { p.sendMessage("町長だけが変更できます");return; }
        Resident r=TownyAPI.getInstance().getResident(target);Town t=TownyAPI.getInstance().getTown(id);if(r==null || t==null || !safeName(r.getName()))return;
        boolean before=outlaw?t.hasOutlaw(r):t.hasTrustedResident(r);
        confirm(p,outlaw?"無法者設定の確認":"町trust設定の確認",()-> {
            if(!mayor(p,id) || (outlaw?t.hasOutlaw(r):t.hasTrustedResident(r))!=before) { p.sendMessage("権限・現在値が変わりました");return; }
            if(nativeCommand(p,"town",(outlaw?"outlaw ":"trust ")+(before?"remove ":"add ")+r.getName()))Bukkit.getScheduler().runTaskLater(this,()-> { if(p.isOnline() && member(p,id))relations(p,id,outlaw,0); },2L);
        },()->relations(p,id,outlaw,0));
    }
    private void relations(Player p,UUID id,boolean outlaw,int requested) {
        if(!member(p,id))return;Town t=TownyAPI.getInstance().getTown(id);List<Resident> rs=new ArrayList<>(outlaw?t.getOutlaws():t.getTrustedResidents());rs.sort(Comparator.comparing(Resident::getName));
        int page=Math.max(0,Math.min(requested,Math.max(0,(rs.size()-1)/45)));Menu m=menu(p,54,outlaw?"町の無法者一覧":"町のtrust一覧");
        for(int i=page*45;i<Math.min(rs.size(),(page+1)*45);i++) { Resident r=rs.get(i);button(m,i-page*45,r.getName(),Material.PLAYER_HEAD,List.of("クリック: 正規Townyから削除","区画trustはこの町一覧に含めません"),()->relation(p,id,r.getUUID(),outlaw)); }
        if(page>0)button(m,45,"前",Material.ARROW,List.of(),()->relations(p,id,outlaw,page-1));if((page+1)*45<rs.size())button(m,53,"次",Material.ARROW,List.of(),()->relations(p,id,outlaw,page+1));
        button(m,47,"名前指定で追加",Material.WRITABLE_BOOK,List.of("町長のみ / Towny住民名を入力"),()->relationInput(p,id,outlaw));
        button(m,48,outlaw?"trustへ":"無法者へ",Material.NAME_TAG,List.of(),()->relations(p,id,!outlaw,0));button(m,49,"戻る",Material.OAK_DOOR,List.of(),()->overview(p,false));show(p,m);
    }
    private void relationInput(Player p,UUID id,boolean outlaw) {
        if(!mayor(p,id)) { p.sendMessage("町長だけが変更できます");return; }
        Policy policy=store.read(id);input(p,id,policy,name->{ Resident r=TownyAPI.getInstance().getResident(name);if(r==null || !safeName(r.getName())) { p.sendMessage("Towny住民を確認できません");relations(p,id,outlaw,0);return; }Town t=TownyAPI.getInstance().getTown(id);if(outlaw?t.hasOutlaw(r):t.hasTrustedResident(r)){p.sendMessage("既に登録されています");relations(p,id,outlaw,0);return;}relation(p,id,r.getUUID(),outlaw); },"追加するTowny住民名を入力してください");
    }
    private void confirm(Player p,String title,Runnable yes,Runnable no) { Menu m=menu(p,27,title);button(m,11,"確認して実行",Material.LIME_WOOL,List.of(),yes);button(m,15,"取消",Material.RED_WOOL,List.of(),no);show(p,m); }
    private void entryToggle(Player p,UUID id,Policy policy) {
        if(!mayor(p,id)) { p.sendMessage("町長だけが変更できます");overview(p,false);return; }
        if(!policy.outlawEntry() && (!warSupported || !getConfig().getBoolean("entry-enable-after-runtime-verification",false))) { p.sendMessage("入域拒否の有効化は戦争連携・乗物・TPの実機検証待ちです");overview(p,false);return; }
        confirm(p,"無法者の入域拒否変更",()-> {
            if(!policy.outlawEntry() && !canEnableEntry(p,id)) { p.sendMessage("安全な領外地点を確認できないためONにできません。町長は安全な領外に立ち、オンライン無法者の領外安全地点を確保してください");overview(p,false);return; }
            update(p,id,policy,q->q.next(!q.outlawEntry(),q.roles(),q.filters(),q.denials()),()->overview(p,false),true);
        },()->overview(p,false));
    }
    private boolean canEnableEntry(Player mayor,UUID target) {
        Town t=TownyAPI.getInstance().getTown(target);if(t==null)return false;List<Boolean> safe=new ArrayList<>();
        for(Resident outlaw:t.getOutlaws()) { Player p=outlaw.getPlayer();if(p!=null && p.isOnline())safe.add(returnPoint(p,target)!=null); }
        return GovernanceRules.canEnableEntry(warSupported && getConfig().getBoolean("entry-enable-after-runtime-verification",false),safeFoot(mayor.getLocation(),target,mayor.getWorld()),safe);
    }
    private List<String> subjects(Player p,Town t,TownBlock b,Policy policy) {
        Resident r=resident(p);List<String> list=new ArrayList<>();
        if(r!=null && t.hasOutlaw(r))list.add("outlaw");
        if(r!=null && (t.hasTrustedResident(r) || b!=null && b.hasTrustedResident(r)))list.add("trust");
        if(r!=null && t.hasResident(r)) { list.add("resident");for(Role role:policy.roles().values())if(role.members().contains(r.getUUID()))list.add("role:"+role.id()); }
        else if(r!=null && r.getNationOrNull()!=null && t.getNationOrNull()!=null && r.getNationOrNull().equals(t.getNationOrNull()))list.add("nation");
        else if(r!=null && r.getTownOrNull()!=null && t.isAlliedWith(r.getTownOrNull()))list.add("ally");else list.add("outsider");
        return list;
    }
    private boolean denied(Player p,Location loc,Action action,Material mat) {
        if(loc==null || mat==null || bypass(p))return false;TownBlock b=TownyAPI.getInstance().getTownBlock(loc);Town t=b==null?null:b.getTownOrNull();if(t==null)return false;
        if(war(t,loc))return false;
        Policy policy=store.read(t.getUUID());
        if(t.getUUID().equals(stranded.get(p.getUniqueId()))) {
            Resident r=resident(p);
            if(!policy.outlawEntry() || !getConfig().getBoolean("entry-enable-after-runtime-verification",false) || r!=null && r.isJailed() || r==null || !t.hasOutlaw(r))stranded.remove(p.getUniqueId());
            else { notify(p,"入域拒否の安全復帰を確認できません。領外へ退出してください");return true; }
        }
        if(store.uncertain(t.getUUID())) { notify(p,"追加設定の保存結果が不明のため操作を停止しています");return true; }
        boolean deny=policy.denies(subjects(p,t,b,policy),action,mat.name());if(deny)notify(p,"町の追加制限により拒否されました（Townyの許可とは別）");return deny;
    }
    private void notify(Player p,String message) { long now=System.currentTimeMillis();if(warnings.getOrDefault(p.getUniqueId(),0L)<=now){warnings.put(p.getUniqueId(),now+3000);p.sendMessage(message);} }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void build(TownyBuildEvent e) { if(denied(e.getPlayer(),e.getLocation(),Action.BUILD,e.getMaterial()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void destroy(TownyDestroyEvent e) { if(denied(e.getPlayer(),e.getLocation(),Action.DESTROY,e.getMaterial()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void switchAction(TownySwitchEvent e) { if(denied(e.getPlayer(),e.getLocation(),Action.SWITCH,e.getMaterial()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void itemAction(TownyItemuseEvent e) { if(denied(e.getPlayer(),e.getLocation(),Action.ITEM_USE,e.getMaterial()))e.setCancelled(true); }
    // Bukkit paths also cover trust/owner shortcuts where Towny action events need not fire.
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void place(BlockPlaceEvent e) { if(denied(e.getPlayer(),e.getBlockPlaced().getLocation(),Action.BUILD,e.getBlockPlaced().getType()) || denied(e.getPlayer(),e.getBlockPlaced().getLocation(),Action.ITEM_USE,e.getItemInHand().getType()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void breakBlock(BlockBreakEvent e) { if(denied(e.getPlayer(),e.getBlock().getLocation(),Action.DESTROY,e.getBlock().getType()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST) public void interact(PlayerInteractEvent e) {
        if(e.getAction()==org.bukkit.event.block.Action.LEFT_CLICK_AIR || e.getAction()==org.bukkit.event.block.Action.LEFT_CLICK_BLOCK)return;
        Location loc=e.getClickedBlock()==null?e.getPlayer().getLocation():e.getClickedBlock().getLocation();
        if(e.getItem()!=null && denied(e.getPlayer(),loc,Action.ITEM_USE,e.getItem().getType()))e.setUseItemInHand(Event.Result.DENY);
        if(e.getClickedBlock()!=null && denied(e.getPlayer(),loc,Action.SWITCH,e.getClickedBlock().getType()))e.setUseInteractedBlock(Event.Result.DENY);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void consume(PlayerItemConsumeEvent e) { if(denied(e.getPlayer(),e.getPlayer().getLocation(),Action.ITEM_USE,e.getItem().getType()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void fill(PlayerBucketFillEvent e) { if(denied(e.getPlayer(),e.getBlockClicked().getLocation(),Action.ITEM_USE,e.getBucket()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void empty(PlayerBucketEmptyEvent e) { if(denied(e.getPlayer(),e.getBlock().getLocation(),Action.ITEM_USE,e.getBucket()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void entity(PlayerInteractEntityEvent e) { ItemStack item=e.getPlayer().getInventory().getItem(e.getHand());if(item!=null && denied(e.getPlayer(),e.getRightClicked().getLocation(),Action.ITEM_USE,item.getType()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void entityAt(PlayerInteractAtEntityEvent e) { entity(e); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void entityPlace(EntityPlaceEvent e) { Player p=e.getPlayer();if(p!=null) { ItemStack item=p.getInventory().getItem(e.getHand());if(denied(p,e.getEntity().getLocation(),Action.ITEM_USE,item.getType()))e.setCancelled(true); } }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void projectile(ProjectileLaunchEvent e) {
        if(!(e.getEntity().getShooter() instanceof Player p))return;Material mat=switch(e.getEntity().getType()) { case ENDER_PEARL->Material.ENDER_PEARL;case SNOWBALL->Material.SNOWBALL;case EGG->Material.EGG;case TRIDENT->Material.TRIDENT;case SPLASH_POTION->Material.SPLASH_POTION;case LINGERING_POTION->Material.LINGERING_POTION;case EXPERIENCE_BOTTLE->Material.EXPERIENCE_BOTTLE;default->null; };
        if(mat!=null && denied(p,p.getLocation(),Action.ITEM_USE,mat))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void bow(EntityShootBowEvent e) { if(e.getEntity() instanceof Player p && e.getBow()!=null && denied(p,p.getLocation(),Action.ITEM_USE,e.getBow().getType()))e.setCancelled(true); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void move(PlayerMoveEvent e) {
        if(e instanceof PlayerTeleportEvent || e.getTo()==null || sameBlock(e.getFrom(),e.getTo()))return;
        if(blockEntry(e.getPlayer(),e.getFrom(),e.getTo(),false)) {
            Town target=TownyAPI.getInstance().getTown(e.getTo());Location safe=safeFoot(e.getFrom(),target.getUUID(),e.getPlayer().getWorld())?e.getFrom():returnPoint(e.getPlayer(),target.getUUID());
            if(safe==null) { e.setCancelled(true);notify(e.getPlayer(),"入域拒否: 安全な領外地点を確認できないため移動を中止しました"); }
            else { e.setTo(safe.clone());notify(e.getPlayer(),"無法者の入域拒否により直前の安全な領外地点へ戻します"); }
        }
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void teleport(PlayerTeleportEvent e) {
        boolean privileged=e.getCause()==PlayerTeleportEvent.TeleportCause.PLUGIN || e.getCause()==PlayerTeleportEvent.TeleportCause.COMMAND;
        if(e.getTo()!=null && blockEntry(e.getPlayer(),e.getFrom(),e.getTo(),privileged)){e.setCancelled(true);notify(e.getPlayer(),"無法者の入域拒否により移動を中止しました");}
    }
    private boolean sameBlock(Location a,Location b) { return Objects.equals(a.getWorld(),b.getWorld()) && a.getBlockX()==b.getBlockX() && a.getBlockY()==b.getBlockY() && a.getBlockZ()==b.getBlockZ(); }
    private boolean blockEntry(Player p,Location from,Location to,boolean privileged) {
        Town target=TownyAPI.getInstance().getTown(to);if(target==null)return false;Town origin=TownyAPI.getInstance().getTown(from);Resident r=resident(p);Policy policy=store.read(target.getUUID());
        return GovernanceRules.entryBlocked(policy.outlawEntry() && getConfig().getBoolean("entry-enable-after-runtime-verification",false),war(target,to),bypass(p),r!=null && r.isJailed(),privileged,r!=null && target.hasOutlaw(r),origin==null?null:origin.getUUID(),target.getUUID());
    }
    private static final Set<Material> HAZARDS=Set.of(Material.LAVA,Material.FIRE,Material.SOUL_FIRE,Material.CACTUS,Material.MAGMA_BLOCK,Material.CAMPFIRE,Material.SOUL_CAMPFIRE,Material.POWDER_SNOW,Material.SWEET_BERRY_BUSH,Material.WITHER_ROSE);
    private boolean safeFoot(Location loc,UUID excluded,World actorWorld) {
        if(loc==null || loc.getWorld()==null || !loc.getWorld().equals(actorWorld) || !loc.getWorld().isChunkLoaded(loc.getBlockX()>>4,loc.getBlockZ()>>4))return false;
        World world=loc.getWorld();int y=loc.getBlockY();if(y<=world.getMinHeight() || y+1>=world.getMaxHeight())return false;
        var feet=loc.getBlock();var head=feet.getRelative(0,1,0);var floor=feet.getRelative(0,-1,0);Town t=TownyAPI.getInstance().getTown(loc);
        GovernanceRules.Safety facts=new GovernanceRules.Safety(true,true,t==null || excluded==null || !excluded.equals(t.getUUID()),feet.isPassable() && head.isPassable() && !feet.isLiquid() && !head.isLiquid(),floor.getType().isSolid(),HAZARDS.contains(feet.getType()) || HAZARDS.contains(head.getType()) || HAZARDS.contains(floor.getType()));
        return facts.valid() && world.getWorldBorder().isInside(loc);
    }
    private void rememberSafe(Player p,Location loc) {
        if(!safeFoot(loc,null,p.getWorld()))return;Town t=TownyAPI.getInstance().getTown(loc);Resident r=resident(p);
        // Never replace the last outside point with a point inside a town outlawing this player.
        if(t!=null && r!=null && t.hasOutlaw(r))return;
        safeFeet.put(p.getUniqueId(),loc.clone());
        UUID stopped=stranded.get(p.getUniqueId());if(stopped!=null && (t==null || !stopped.equals(t.getUUID())))stranded.remove(p.getUniqueId());
    }
    private Location returnPoint(Player p,UUID target) { Location point=safeFeet.get(p.getUniqueId());return safeFoot(point,target,p.getWorld())?point.clone():null; }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void movedSafely(PlayerMoveEvent e) { if(!(e instanceof PlayerTeleportEvent) && e.getTo()!=null)rememberSafe(e.getPlayer(),e.getTo()); }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void teleportedSafely(PlayerTeleportEvent e) { if(e.getTo()!=null) {
        if(e.getCause()==PlayerTeleportEvent.TeleportCause.PLUGIN || e.getCause()==PlayerTeleportEvent.TeleportCause.COMMAND)transferGenerations.merge(e.getPlayer().getUniqueId(),1L,Long::sum);
        UUID stopped=stranded.get(e.getPlayer().getUniqueId());Town t=TownyAPI.getInstance().getTown(e.getTo());if(stopped!=null && (t==null || !stopped.equals(t.getUUID())))stranded.remove(e.getPlayer().getUniqueId());rememberSafe(e.getPlayer(),e.getTo()); } }
    @EventHandler public void joined(PlayerJoinEvent e) { Bukkit.getScheduler().runTask(this,()-> { if(e.getPlayer().isOnline())rememberSafe(e.getPlayer(),e.getPlayer().getLocation()); }); }
    @EventHandler(priority=EventPriority.MONITOR) public void respawned(PlayerRespawnEvent e) { transferGenerations.merge(e.getPlayer().getUniqueId(),1L,Long::sum);Bukkit.getScheduler().runTask(this,()-> { if(e.getPlayer().isOnline())rememberSafe(e.getPlayer(),e.getPlayer().getLocation()); }); }
    private List<Player> passengers(Entity entity) {
        List<Player> players=new ArrayList<>();Deque<Entity> todo=new ArrayDeque<>(entity.getPassengers());Set<UUID> seen=new HashSet<>();
        while(!todo.isEmpty() && seen.size()<64) { Entity child=todo.removeFirst();if(!seen.add(child.getUniqueId()))continue;if(child instanceof Player p)players.add(p);todo.addAll(child.getPassengers()); }
        return players;
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void boarding(VehicleEnterEvent e) {
        if(!(e.getEntered() instanceof Player p))return;Town t=TownyAPI.getInstance().getTown(e.getVehicle().getLocation());Resident r=resident(p);
        if(t!=null && r!=null && t.hasOutlaw(r) && store.read(t.getUUID()).outlawEntry() && !war(t,e.getVehicle().getLocation()) && !bypass(p) && !r.isJailed() && getConfig().getBoolean("entry-enable-after-runtime-verification",false) && returnPoint(p,t.getUUID())==null) {
            e.setCancelled(true);notify(p,"安全な領外地点が無いため、この町での乗車を拒否しました。徒歩で領外へ退出してください");
        }
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void vehicleMoved(VehicleMoveEvent e) {
        Vehicle vehicle=e.getVehicle();List<Player> original=passengers(vehicle);if(original.isEmpty() || vehicleReturns.contains(vehicle.getUniqueId()))return;
        Town target=TownyAPI.getInstance().getTown(e.getTo());if(target==null)return;UUID targetId=target.getUUID();Location from=e.getFrom().clone();
        boolean blocked=original.stream().anyMatch(p->blockEntry(p,from,e.getTo(),false));
        if(!blocked) { for(Player p:original)rememberSafe(p,p.getLocation());return; }
        Map<UUID,Long> generations=new HashMap<>();for(Player p:original)generations.put(p.getUniqueId(),transferGenerations.getOrDefault(p.getUniqueId(),0L));
        vehicleReturns.add(vehicle.getUniqueId());vehicle.setVelocity(new Vector());
        Bukkit.getScheduler().runTask(this,()-> {
            try {
                if(!vehicle.isValid() || !Objects.equals(vehicle.getWorld(),from.getWorld()))return;
                List<Player> current=passengers(vehicle);
                List<Player> rejected=new ArrayList<>();Map<UUID,Location> points=new HashMap<>();
                for(Player p:original)if(p.isOnline() && GovernanceRules.shouldReturnPassenger(Objects.equals(generations.get(p.getUniqueId()),transferGenerations.getOrDefault(p.getUniqueId(),0L)),targetId.equals(TownyAPI.getInstance().getTownUUID(p.getLocation())),blockEntry(p,from,p.getLocation(),false))) { rejected.add(p);points.put(p.getUniqueId(),returnPoint(p,targetId)); }
                for(Player p:current)if(!original.contains(p) && targetId.equals(TownyAPI.getInstance().getTownUUID(p.getLocation())) && blockEntry(p,from,p.getLocation(),false)) { rejected.add(p);points.put(p.getUniqueId(),returnPoint(p,targetId)); }
                if(rejected.isEmpty())return; // War/jail/outlaw/TP/membership may have changed during the tick.
                vehicle.setVelocity(new Vector());
                // Keep other protection's cancellation. Paper RETAIN_PASSENGERS also handles a boat/horse chain.
                boolean privilegedRider=current.stream().anyMatch(p->generations.containsKey(p.getUniqueId()) && !Objects.equals(generations.get(p.getUniqueId()),transferGenerations.getOrDefault(p.getUniqueId(),0L)));
                boolean returnedVehicle=!privilegedRider && vehiclePointSafe(vehicle,from,targetId) && vehicle.teleport(from,PlayerTeleportEvent.TeleportCause.PLUGIN,TeleportFlag.EntityState.RETAIN_PASSENGERS);
                for(Player p:rejected) {
                    Location safe=points.get(p.getUniqueId());
                    if(safe!=null && safeFoot(safe,targetId,p.getWorld())) {
                        boolean detached=!p.isInsideVehicle() || p.leaveVehicle();
                        boolean returned=detached && p.teleport(safe,PlayerTeleportEvent.TeleportCause.PLUGIN);
                        if(returned) { rememberSafe(p,safe);stranded.remove(p.getUniqueId());notify(p,"乗物での入域拒否により直前の安全な領外地点へ戻しました"); }
                        else if(!returnedVehicle) { stranded.put(p.getUniqueId(),targetId);notify(p,"安全復帰が既存の保護に拒否されました。領外へ退出してください。自動再実行しません"); }
                        else notify(p,"安全な降車は拒否されたため、乗物ごと領外へ戻しました");
                    } else if(returnedVehicle)notify(p,"安全な降車地点が無いため乗物ごと領外へ戻しました。安全な領外で降車してください");
                    else { stranded.put(p.getUniqueId(),targetId);notify(p,"安全な領外地点を確認できません。追加操作を停止しました。領外へ退出してください");warn("Vehicle return unresolved: vehicle="+vehicle.getUniqueId()+" town="+targetId); }
                }
            } finally { vehicleReturns.remove(vehicle.getUniqueId()); }
        });
    }
    private boolean vehiclePointSafe(Vehicle vehicle,Location loc,UUID target) {
        if(loc.getWorld()==null || !Objects.equals(loc.getWorld(),vehicle.getWorld()) || !loc.getWorld().isChunkLoaded(loc.getBlockX()>>4,loc.getBlockZ()>>4))return false;
        Town t=TownyAPI.getInstance().getTown(loc);if(t!=null && target.equals(t.getUUID()))return false;
        World world=loc.getWorld();if(loc.getBlockY()<=world.getMinHeight() || loc.getBlockY()+1>=world.getMaxHeight() || !world.getWorldBorder().isInside(loc))return false;
        double half=Math.max(0.3,vehicle.getWidth()/2);
        double occupiedHeight=Math.max(3.0,vehicle.getHeight());
        for(Player rider:passengers(vehicle))occupiedHeight=Math.max(occupiedHeight,rider.getLocation().getY()-vehicle.getLocation().getY()+rider.getHeight());
        int vertical=GovernanceRules.occupiedVerticalBlocks(loc.getY(),occupiedHeight);if(vertical<1 || vertical>12 || loc.getBlockY()+vertical>=world.getMaxHeight())return false;
        for(double dx:new double[]{-half,half})for(double dz:new double[]{-half,half}) {
            Location corner=loc.clone().add(dx,0,dz);if(!world.isChunkLoaded(corner.getBlockX()>>4,corner.getBlockZ()>>4) || !world.getWorldBorder().isInside(corner))return false;
        }
        return GovernanceRules.occupiedColumnsSafe(loc.getX(),loc.getZ(),half,(bx,bz)-> {
            if(!world.isChunkLoaded(bx>>4,bz>>4))return false;
            Location column=new Location(world,bx+0.5,loc.getY(),bz+0.5);Town columnTown=TownyAPI.getInstance().getTown(column);
            if(columnTown!=null && target.equals(columnTown.getUUID()))return false;
            var base=world.getBlockAt(bx,loc.getBlockY(),bz);var floor=base.getRelative(0,-1,0);
            if(HAZARDS.contains(floor.getType()))return false;
            boolean waterSupport=vehicle instanceof Boat && (base.getType()==Material.WATER || floor.getType()==Material.WATER);
            if(!waterSupport && !floor.getType().isSolid())return false;
            for(int y=0;y<vertical;y++) { var body=base.getRelative(0,y,0);if(!body.isPassable() || HAZARDS.contains(body.getType()) || y>0 && body.isLiquid())return false; }
            return true;
        });
    }
    @EventHandler public void quit(PlayerQuitEvent e) { UUID id=e.getPlayer().getUniqueId();inputs.remove(id);menus.remove(id);warnings.remove(id);safeFeet.remove(id);stranded.remove(id);transferGenerations.remove(id); }
    private void back(Player p) { PluginCommand cmd=getServer().getPluginCommand("townygui:townygui");if(cmd!=null && cmd.getPlugin().getName().equals("TownyGUI")){p.closeInventory();p.performCommand("townygui:townygui");}else p.closeInventory(); }
}
