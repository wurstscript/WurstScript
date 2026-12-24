package de.peeeq.wurstio.jassinterpreter.providers;

import de.peeeq.wurstio.jassinterpreter.Implements;
import de.peeeq.wurstscript.intermediatelang.*;
import de.peeeq.wurstscript.intermediatelang.interpreter.AbstractInterpreter;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

public class GamecacheProvider extends Provider {
    public GamecacheProvider(AbstractInterpreter interpreter) {
        super(interpreter);
    }

    public record Entry(ILconstString mission, ILconstString key, ILconst value) {}

    private record Slot(String mission, String key, Class<?> type) {}

    public static final class Cache {
        private final ILconstString name;
        private final Map<Slot, Entry> data = new LinkedHashMap<>();

        private Cache(ILconstString name) {
            this.name = name;
        }

        public ILconstString name() {
            return name;
        }

        public Collection<Entry> entries() {
            return data.values();
        }
    }

    private static Cache cache(IlConstHandle ht) {
        return (Cache) ht.getObj();
    }

    public IlConstHandle InitGameCache(ILconstString name) {
        return new IlConstHandle(name.getVal(), new Cache(name));
    }

    @Implements(funcNames = {"StoreInteger", "StoreReal", "StoreBoolean", "StoreUnit", "StoreString" })
    public void Store(IlConstHandle ht, ILconstString key1, ILconstString key2, ILconst value) {
        cache(ht).data.put(new Slot(key1.getVal(), key2.getVal(), value.getClass()), new Entry(key1, key2, value));
    }

    @Implements(funcNames = {"SyncStoredInteger", "SyncStoredReal", "SyncStoredBoolean", "SyncStoredUnit", "SyncStoredString" })
    public void Sync(IlConstHandle ht, ILconstString key1, ILconstString key2, ILconst value) {
        // TODO not implemented
    }

    public ILconstInt GetStoredInteger(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return haveSaved(ht, key1, key2, ILconstInt.class) ? load(ht, key1, key2, ILconstInt.class) : ILconstInt.create(0);
    }

    public ILconstReal GetStoredReal(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return haveSaved(ht, key1, key2, ILconstReal.class) ? load(ht, key1, key2, ILconstReal.class) : new ILconstReal(0);
    }

    public ILconstString GetStoredString(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return haveSaved(ht, key1, key2, ILconstString.class) ? load(ht, key1, key2, ILconstString.class) : ILconstString.fromText("");
    }

    public ILconstBool GetStoredBoolean(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return haveSaved(ht, key1, key2, ILconstBool.class) ? load(ht, key1, key2, ILconstBool.class) : ILconstBool.FALSE;
    }

    public IlConstHandle RestoreUnit(IlConstHandle ht, ILconstString key1, ILconstString key2, IlConstHandle player, ILconstReal x, ILconstReal y, ILconstReal facing) {
        return load(ht, key1, key2, IlConstHandle.class);
    }

    public void FlushGameCache(IlConstHandle ht) {
        cache(ht).data.clear();
    }

    public void FlushStoredMission(IlConstHandle ht, ILconstString missionKey) {
        cache(ht).data.keySet().removeIf(slot -> slot.mission().equalsIgnoreCase(missionKey.getVal()));
    }

    public void FlushStoredInteger(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        removeSaved(ht, key1, key2, ILconstInt.class);
    }

    public void FlushStoredReal(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        removeSaved(ht, key1, key2, ILconstReal.class);
    }

    public void FlushStoredBoolean(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        removeSaved(ht, key1, key2, ILconstBool.class);
    }

    public void FlushStoredString(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        removeSaved(ht, key1, key2, ILconstString.class);
    }

    public void FlushStoredUnit(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        removeSaved(ht, key1, key2, IlConstHandle.class);
    }

    public ILconstBool HaveStoredString(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstString.class));
    }

    public ILconstBool HaveStoredInteger(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstInt.class));
    }

    public ILconstBool HaveStoredReal(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstReal.class));
    }

    public ILconstBool HaveStoredBoolean(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstBool.class));
    }

    public ILconstBool HaveStoredUnit(IlConstHandle ht, ILconstString key1, ILconstString key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, IlConstHandle.class));
    }

    private <T> T load(IlConstHandle ht, ILconstString key1, ILconstString key2, Class<T> clazz) {
        Entry entry = cache(ht).data.get(new Slot(key1.getVal(), key2.getVal(), clazz));
        return entry == null ? null : clazz.cast(entry.value());
    }

    private void removeSaved(IlConstHandle ht, ILconstString key1, ILconstString key2, Class<?> type) {
        cache(ht).data.remove(new Slot(key1.getVal(), key2.getVal(), type));
    }

    private boolean haveSaved(IlConstHandle ht, ILconstString key1, ILconstString key2, Class<?> type) {
        return cache(ht).data.containsKey(new Slot(key1.getVal(), key2.getVal(), type));
    }
}
