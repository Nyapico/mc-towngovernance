package net.domcraft.towngovernance;

import java.util.*;

/** Additional restrictions only. These decisions never authorize a Towny-denied action. */
public final class GovernanceRules {
    public enum Mode { OFF, ALLOW, DENY, ALL_DENY }
    public enum Action { BUILD, DESTROY, SWITCH, ITEM_USE }
    public record Filter(Mode mode, Set<String> materials) {
        public Filter { Objects.requireNonNull(mode); materials=Set.copyOf(materials); if(materials.size()>32) throw new IllegalArgumentException("各リストは32種類までです"); }
        public boolean denies(String material) {
            return switch(mode) { case OFF -> false; case ALL_DENY -> true; case ALLOW -> !materials.contains(material); case DENY -> materials.contains(material); };
        }
    }
    public record Role(UUID id, String label, Set<UUID> members) {
        public Role { Objects.requireNonNull(id); label=GovernanceRules.label(label); members=Set.copyOf(members); }
    }
    public record Policy(long revision, boolean outlawEntry, Map<UUID,Role> roles, Map<String,Filter> filters, Map<String,Set<Action>> denials) {
        public Policy {
            if(revision<0 || roles.size()>5) throw new IllegalArgumentException("役職は5種類までです");
            roles=Map.copyOf(roles); filters=Map.copyOf(filters);
            Map<String,Set<Action>> copy=new HashMap<>(); denials.forEach((k,v)->copy.put(k,Set.copyOf(v))); denials=Map.copyOf(copy);
            for(var e:roles.entrySet()) if(!e.getKey().equals(e.getValue().id())) throw new IllegalArgumentException("役職IDが一致しません");
            for(String subject:filters.keySet()) subject(subject,roles);
            for(String subject:denials.keySet()) subject(subject,roles);
        }
        public static Policy empty() { return new Policy(0,false,Map.of(),Map.of(),Map.of()); }
        public Policy next(boolean entry, Map<UUID,Role> newRoles, Map<String,Filter> newFilters, Map<String,Set<Action>> newDenials) {
            return new Policy(revision+1,entry,newRoles,newFilters,newDenials);
        }
        public Filter filter(String subject) { return filters.getOrDefault(subject,new Filter(Mode.OFF,Set.of())); }
        public boolean denies(Collection<String> subjects,Action action,String material) {
            for(String s:subjects) {
                if(denials.getOrDefault(s,Set.of()).contains(action)) return true;
                if(action==Action.ITEM_USE && filter(s).denies(material)) return true;
            }
            return false;
        }
    }
    public static String label(String input) {
        String s=input.strip(); int count=s.codePointCount(0,s.length());
        if(count<1 || count>16 || s.codePoints().anyMatch(c->Character.isISOControl(c) || Character.getType(c)==Character.FORMAT || c=='§'))
            throw new IllegalArgumentException("表示名は装飾なしの1～16文字です");
        return s;
    }
    private static void subject(String s,Map<UUID,Role> roles) {
        if(Set.of("resident","nation","ally","outsider","trust","outlaw").contains(s)) return;
        if(s.startsWith("role:") && roles.containsKey(UUID.fromString(s.substring(5)))) return;
        throw new IllegalArgumentException("追加制限の対象が不正です");
    }
    public static boolean entryBlocked(boolean configured,boolean war,boolean bypass,boolean jailed,boolean privilegedTransfer,boolean outlaw,UUID fromTown,UUID toTown) {
        return configured && !war && !bypass && !jailed && !privilegedTransfer && outlaw && toTown!=null && !toTown.equals(fromTown);
    }
    public record Safety(boolean sameWorld,boolean loaded,boolean outsideTarget,boolean passableBody,boolean solidFloor,boolean hazardous) {
        public boolean valid() { return sameWorld && loaded && outsideTarget && passableBody && solidFloor && !hazardous; }
    }
    public static boolean canEnableEntry(boolean verifiedIntegration,boolean mayorSafe,Collection<Boolean> knownOutlawSafe) {
        return verifiedIntegration && mayorSafe && knownOutlawSafe.stream().allMatch(Boolean::booleanValue);
    }
    public static boolean shouldReturnPassenger(boolean sameTransferGeneration,boolean stillAtTarget,boolean stillBlocked) {
        return sameTransferGeneration && stillAtTarget && stillBlocked;
    }
    @FunctionalInterface public interface ColumnSafety { boolean safe(int blockX,int blockZ); }
    public static int occupiedVerticalBlocks(double originY,double height) {
        if(!Double.isFinite(originY) || !Double.isFinite(height) || height<=0 || height>12)return -1;
        return (int)Math.ceil(originY-Math.floor(originY)+height);
    }
    /** Includes every block column touched by the occupied horizontal AABB, including its center. */
    public static boolean occupiedColumnsSafe(double x,double z,double halfWidth,ColumnSafety check) {
        if(!Double.isFinite(x) || !Double.isFinite(z) || !Double.isFinite(halfWidth) || halfWidth<0 || halfWidth>6
                || x-halfWidth<Integer.MIN_VALUE || z-halfWidth<Integer.MIN_VALUE || x+halfWidth>=Integer.MAX_VALUE || z+halfWidth>=Integer.MAX_VALUE)return false;
        int minX=(int)Math.floor(x-halfWidth),maxX=(int)Math.floor(x+halfWidth),minZ=(int)Math.floor(z-halfWidth),maxZ=(int)Math.floor(z+halfWidth);
        for(int bx=minX;bx<=maxX;bx++)for(int bz=minZ;bz<=maxZ;bz++)if(!check.safe(bx,bz))return false;
        return true;
    }
    private GovernanceRules() {}
}
