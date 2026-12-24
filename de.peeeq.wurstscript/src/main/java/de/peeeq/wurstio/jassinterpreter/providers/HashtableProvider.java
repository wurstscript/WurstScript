package de.peeeq.wurstio.jassinterpreter.providers;

import de.peeeq.wurstio.jassinterpreter.Implements;
import de.peeeq.wurstio.jassinterpreter.mocks.DestructableMock;
import de.peeeq.wurstio.jassinterpreter.mocks.ItemMock;
import de.peeeq.wurstio.jassinterpreter.mocks.UnitMock;
import de.peeeq.wurstscript.intermediatelang.*;
import de.peeeq.wurstscript.intermediatelang.interpreter.AbstractInterpreter;
import de.peeeq.wurstscript.translation.imtranslation.LuaHashtable;

import java.util.*;

/**
 * The hashtable natives, as measured on the 3.0.0 client (the Lua backend's emulation, {@link LuaHashtable}, answers
 * the same): handle loads are typed, saving a null handle stores nothing, FlushParentHashtable destroys the
 * hashtable, and a null hashtable answers every load with its default and ignores every write.
 */
public class HashtableProvider extends Provider {
    public HashtableProvider(AbstractInterpreter interpreter) {
        super(interpreter);
    }

    public static class WurstHashtable {
        private final Map<Integer, Map<Integer, Map<Class<?>, Entry>>> data = new LinkedHashMap<>();
        /** The type of the native each handle was saved with, under the same keys. */
        private final Map<Integer, Map<Integer, String>> handleTypes = new LinkedHashMap<>();
        /** Set by FlushParentHashtable, which destroys the hashtable: nothing saved afterwards stays. */
        private boolean destroyed;

        public void save(int parentKey, int childKey, Object value) {
            save(ILconstInt.create(parentKey), ILconstInt.create(childKey), value);
        }

        private void save(ILconstInt parentKey, ILconstInt childKey, Object value) {
            if (destroyed) {
                return;
            }
            data.computeIfAbsent(parentKey.getVal(), k -> new LinkedHashMap<>(8))
                .computeIfAbsent(childKey.getVal(), k -> new LinkedHashMap<>(2))
                .put(value.getClass(), new Entry(parentKey, childKey, value));
        }

        @SuppressWarnings("unchecked")
        public <T> T get(int parentKey, int childKey, Class<T> clazz) {
            Map<Integer, Map<Class<?>, Entry>> parent = data.get(parentKey);
            if (parent == null) return null;
            Map<Class<?>, Entry> child = parent.get(childKey);
            if (child == null) return null;
            Entry entry = child.get(clazz);
            return entry == null ? null : (T) entry.value();
        }

        public boolean has(int parentKey, int childKey, Class<?> clazz) {
            Map<Integer, Map<Class<?>, Entry>> parent = data.get(parentKey);
            if (parent == null) return false;
            Map<Class<?>, Entry> child = parent.get(childKey);
            return child != null && child.containsKey(clazz);
        }

        public void saveHandleType(int parentKey, int childKey, String type) {
            if (!destroyed) {
                handleTypes.computeIfAbsent(parentKey, k -> new LinkedHashMap<>(8)).put(childKey, type);
            }
        }

        public @org.eclipse.jdt.annotation.Nullable String handleType(int parentKey, int childKey) {
            Map<Integer, String> parent = handleTypes.get(parentKey);
            return parent == null ? null : parent.get(childKey);
        }

        public void remove(int parentKey, int childKey, Class<?> clazz) {
            if (clazz == IlConstHandle.class) {
                Map<Integer, String> types = handleTypes.get(parentKey);
                if (types != null) {
                    types.remove(childKey);
                }
            }
            Map<Integer, Map<Class<?>, Entry>> parent = data.get(parentKey);
            if (parent != null) {
                Map<Class<?>, Entry> child = parent.get(childKey);
                if (child != null) {
                    child.remove(clazz);
                    if (child.isEmpty()) {
                        parent.remove(childKey);
                        if (parent.isEmpty()) {
                            data.remove(parentKey);
                        }
                    }
                }
            }
        }

        public void flushParent() {
            data.clear();
            handleTypes.clear();
            destroyed = true;
        }

        /** Whether FlushParentHashtable destroyed it. */
        public boolean isDestroyed() {
            return destroyed;
        }

        public void flushChild(int parentKey) {
            data.remove(parentKey);
            handleTypes.remove(parentKey);
        }

        // Keep the original key constants on each typed slot. Numeric lookup still uses just
        // their values. Replacing or removing the slot retires its references as well.
        public record Entry(ILconstInt parentKey, ILconstInt childKey, Object value) {}

        public List<Entry> entries() {
            List<Entry> result = new ArrayList<>();
            for (var parent : data.values()) {
                for (var child : parent.values()) {
                    result.addAll(child.values());
                }
            }
            return result;
        }
    }

    public IlConstHandle InitHashtable() {
        return new IlConstHandle(NameProvider.getRandomName("ht"), new WurstHashtable());
    }

    @Implements(funcNames = {"SaveInteger", "SaveReal", "SaveBoolean", "SavePlayerHandle", "SaveWidgetHandle", "SaveDestructableHandle",
            "SaveItemHandle", "SaveUnitHandle", "SaveAbilityHandle", "SaveTimerHandle", "SaveTriggerHandle", "SaveTriggerConditionHandle",
            "SaveTriggerActionHandle", "SaveTriggerEventHandle", "SaveForceHandle", "SaveGroupHandle", "SaveLocationHandle", "SaveRectHandle",
            "SaveBooleanExprHandle", "SaveSoundHandle", "SaveEffectHandle", "SaveUnitPoolHandle", "SaveItemPoolHandle", "SaveQuestHandle",
            "SaveQuestItemHandle", "SaveDefeatConditionHandle", "SaveTimerDialogHandle", "SaveLeaderboardHandle", "SaveMultiboardHandle",
            "SaveMultiboardItemHandle", "SaveTrackableHandle", "SaveDialogHandle", "SaveButtonHandle", "SaveTextTagHandle", "SaveLightningHandle",
            "SaveImageHandle", "SaveUbersplatHandle", "SaveRegionHandle", "SaveFogStateHandle", "SaveFogModifierHandle", "SaveAgentHandle",
            "SaveHashtableHandle", "SaveFrameHandle",
    })
    public void Save(String nativeName, IlConstHandle ht, ILconstInt key1, ILconstInt key2, ILconst value) {
        if (ht == null || value instanceof ILconstNull) {
            // Measured on the 3.0.0 client: saving a null handle stores nothing, and a handle already
            // saved under the key stays.
            return;
        }
        WurstHashtable table = (WurstHashtable) ht.getObj();
        table.save(key1, key2, value);
        if (value instanceof IlConstHandle) {
            table.saveHandleType(key1.getVal(), key2.getVal(), LuaHashtable.handleTypeOf(nativeName));
        }
    }

    private static @org.eclipse.jdt.annotation.Nullable WurstHashtable tableOf(IlConstHandle ht) {
        return ht == null ? null : (WurstHashtable) ht.getObj();
    }

    public ILconstInt LoadInteger(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        WurstHashtable table = tableOf(ht);
        ILconstInt res = table == null ? null : table.get(key1.getVal(), key2.getVal(), ILconstInt.class);
        return res != null ? res : ILconstInt.create(0);
    }

    public ILconstReal LoadReal(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        WurstHashtable table = tableOf(ht);
        ILconstReal res = table == null ? null : table.get(key1.getVal(), key2.getVal(), ILconstReal.class);
        return res != null ? res : new ILconstReal(0);
    }

    /** Measured on the 3.0.0 client: saving a null string does store it, replacing what was there,
     *  and it loads as null. It is kept as {@link ILconstNull} in the string slot. */
    public ILconstBool SaveStr(IlConstHandle ht, ILconstInt key1, ILconstInt key2, ILconst value) {
        if (ht == null) {
            return ILconstBool.FALSE;
        }
        RemoveSavedString(ht, key1, key2);
        WurstHashtable table = (WurstHashtable) ht.getObj();
        table.save(key1, key2, value);
        return ILconstBool.TRUE;
    }

    /** Measured on the 3.0.0 client: a missing string loads as null, not as "". */
    public ILconst LoadStr(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        WurstHashtable table = tableOf(ht);
        if (table == null) {
            return ILconstNull.instance();
        }
        ILconst res = table.get(key1.getVal(), key2.getVal(), ILconstString.class);
        if (res == null) {
            res = table.get(key1.getVal(), key2.getVal(), ILconstNull.class);
        }
        return res != null ? res : ILconstNull.instance();
    }

    public ILconstBool LoadBoolean(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        WurstHashtable table = tableOf(ht);
        ILconstBool res = table == null ? null : table.get(key1.getVal(), key2.getVal(), ILconstBool.class);
        return res != null ? res : ILconstBool.FALSE;
    }

    @Implements(funcNames = {"LoadPlayerHandle", "LoadWidgetHandle", "LoadDestructableHandle", "LoadItemHandle",
            "LoadUnitHandle", "LoadAbilityHandle",
            "LoadTimerHandle", "LoadTriggerHandle", "LoadTriggerConditionHandle", "LoadTriggerActionHandle", "LoadTriggerEventHandle", "LoadForceHandle",
            "LoadGroupHandle", "LoadLocationHandle", "LoadRectHandle", "LoadBooleanExprHandle", "LoadSoundHandle", "LoadEffectHandle", "LoadUnitPoolHandle",
            "LoadItemPoolHandle", "LoadQuestHandle", "LoadQuestItemHandle", "LoadDefeatConditionHandle", "LoadTimerDialogHandle", "LoadLeaderboardHandle",
            "LoadMultiboardHandle", "LoadMultiboardItemHandle", "LoadTrackableHandle", "LoadDialogHandle", "LoadButtonHandle", "LoadTextTagHandle",
            "LoadLightningHandle", "LoadImageHandle", "LoadUbersplatHandle", "LoadRegionHandle", "LoadFogStateHandle", "LoadFogModifierHandle",
            "LoadHashtableHandle", "LoadFrameHandle"})
    public ILconst LoadHandle(String nativeName, IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        WurstHashtable table = tableOf(ht);
        IlConstHandle handle = table == null ? null : table.get(key1.getVal(), key2.getVal(), IlConstHandle.class);
        if (handle == null) {
            return ILconstNull.instance();
        }
        // Measured on the 3.0.0 client: handle loads are typed. A saved unit loads as itself through LoadUnitHandle
        // and LoadWidgetHandle and as null through LoadItemHandle or LoadTimerHandle.
        String type = LuaHashtable.handleTypeOf(nativeName);
        String saved = table.handleType(key1.getVal(), key2.getVal());
        if (saved == null || !LuaHashtable.acceptedTags(type).contains(saved)) {
            return ILconstNull.instance();
        }
        if (saved.equals(type) || (type.equals("Widget") && LuaHashtable.WIDGET_TYPES.contains(saved))) {
            return handle;
        }
        // Saved through a supertype (a widget, an agent): what the handle is decides, where the mock tells.
        Class<?> required = switch (type) {
            case "Unit" -> UnitMock.class;
            case "Item" -> ItemMock.class;
            case "Destructable" -> DestructableMock.class;
            default -> null;
        };
        Object obj = handle.getObj();
        if (type.equals("Widget")) {
            return obj instanceof UnitMock || obj instanceof ItemMock || obj instanceof DestructableMock
                || saved.equals("Widget") ? handle : ILconstNull.instance();
        }
        return required == null || required.isInstance(obj) ? handle : ILconstNull.instance();
    }

    /** Measured on the 3.0.0 client: the hashtable is destroyed, nothing saved to it afterwards stays. */
    public void FlushParentHashtable(IlConstHandle ht) {
        WurstHashtable table = tableOf(ht);
        if (table != null) {
            table.flushParent();
        }
    }

    public void FlushChildHashtable(IlConstHandle ht, ILconstInt parentKey) {
        WurstHashtable table = tableOf(ht);
        if (table != null) {
            table.flushChild(parentKey.getVal());
        }
    }

    public void RemoveSavedInteger(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        removeSaved(ht, key1, key2, ILconstInt.class);
    }

    public void RemoveSavedReal(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        removeSaved(ht, key1, key2, ILconstReal.class);
    }

    public void RemoveSavedBoolean(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        removeSaved(ht, key1, key2, ILconstBool.class);
    }

    public void RemoveSavedString(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        removeSaved(ht, key1, key2, ILconstString.class);
        removeSaved(ht, key1, key2, ILconstNull.class);
    }

    public void RemoveSavedHandle(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        removeSaved(ht, key1, key2, IlConstHandle.class);
    }

    public ILconstBool HaveSavedString(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstString.class)
                || haveSaved(ht, key1, key2, ILconstNull.class));
    }

    public ILconstBool HaveSavedInteger(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstInt.class));
    }

    public ILconstBool HaveSavedReal(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstReal.class));
    }

    public ILconstBool HaveSavedBoolean(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, ILconstBool.class));
    }

    public ILconstBool HaveSavedHandle(IlConstHandle ht, ILconstInt key1, ILconstInt key2) {
        return ILconstBool.instance(haveSaved(ht, key1, key2, IlConstHandle.class));
    }

    private <T> void removeSaved(IlConstHandle ht, ILconstInt key1, ILconstInt key2, Class<T> clazz) {
        WurstHashtable table = tableOf(ht);
        if (table != null) {
            table.remove(key1.getVal(), key2.getVal(), clazz);
        }
    }

    private <T> boolean haveSaved(IlConstHandle ht, ILconstInt key1, ILconstInt key2, Class<T> clazz) {
        WurstHashtable table = tableOf(ht);
        return table != null && table.has(key1.getVal(), key2.getVal(), clazz);
    }
}
