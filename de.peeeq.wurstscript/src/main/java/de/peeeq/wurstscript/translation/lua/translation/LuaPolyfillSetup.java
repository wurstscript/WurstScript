package de.peeeq.wurstscript.translation.lua.translation;

import de.peeeq.wurstscript.intermediatelang.ILconstString;
import de.peeeq.wurstscript.luaAst.*;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static de.peeeq.wurstscript.translation.lua.translation.ExprTranslation.WURST_SUPERTYPES;

/**
 * Builds and registers the Wurst Lua infrastructure functions that are always
 * emitted into the generated script, regardless of what user code looks like.
 */
class LuaPolyfillSetup {

    private LuaPolyfillSetup() {}

    static void createInstanceOfFunction(LuaTranslator tr) {
        tr.instanceOfFunction.getParams().add(LuaAst.LuaVariable("x", LuaAst.LuaNoExpr()));
        tr.instanceOfFunction.getParams().add(LuaAst.LuaVariable("A", LuaAst.LuaNoExpr()));
        // Reading a nil key is a nil result, not an error, so one lookup covers the nil object too.
        tr.instanceOfFunction.getBody().add(LuaAst.LuaLiteral("local descriptor = __wurst_objectClass[x]"));
        tr.instanceOfFunction.getBody().add(LuaAst.LuaLiteral(
            "return descriptor ~= nil and descriptor." + WURST_SUPERTYPES + "[A] == true"));
        tr.luaModel.add(tr.instanceOfFunction);
    }

    /**
     * KNOWN LIMITATION: both index maps hold strong references in both
     * directions, so every handle/object/string that ever crosses typecasting
     * is retained for the rest of the game. Weak tables would break round
     * trips (index -> object must survive as long as the index is stored
     * anywhere, e.g. in a hashtable), so this is accepted for now; avoid
     * typecasting handles in unbounded quantities.
     */
    static void createObjectIndexFunctions(LuaTranslator tr) {
        // The maps are made by the bootstrap; until then they read as nil, so they need no declaration.
        LuaVariable objectIndexMap = LuaAst.LuaVariable("__wurst_objectIndexMap", LuaAst.LuaNoExpr());
        tr.deferMainInit(LuaAst.LuaAssignment(LuaAst.LuaExprVarAccess(objectIndexMap), LuaAst.LuaTableConstructor(LuaAst.LuaTableFields(
            LuaAst.LuaTableNamedField("counter", LuaAst.LuaExprIntVal("0"))
        ))));

        LuaVariable numberWrapperMap = LuaAst.LuaVariable("__wurst_number_wrapper_map", LuaAst.LuaNoExpr());
        tr.deferMainInit(LuaAst.LuaAssignment(LuaAst.LuaExprVarAccess(numberWrapperMap), LuaAst.LuaTableConstructor(LuaAst.LuaTableFields(
            LuaAst.LuaTableNamedField("counter", LuaAst.LuaExprIntVal("0"))
        ))));

        {
            String[] code = {
                "if x == nil then",
                "    return 0",
                "end",
                "if type(x) == \"number\" then",
                "    if __wurst_number_wrapper_map[x] then",
                "        x = __wurst_number_wrapper_map[x]",
                "    else",
                "        local obj = {__wurst_boxed_number = x}",
                "        __wurst_number_wrapper_map[x] = obj",
                "        x = obj",
                "    end",
                "end",
                "if __wurst_objectIndexMap[x] then",
                "    return __wurst_objectIndexMap[x]",
                "else",
                "   local r = __wurst_objectIndexMap.counter + 1",
                "   __wurst_objectIndexMap.counter = r",
                "   __wurst_objectIndexMap[r] = x",
                "   __wurst_objectIndexMap[x] = r",
                "   return r",
                "end"
            };

            tr.toIndexFunction.getParams().add(LuaAst.LuaVariable("x", LuaAst.LuaNoExpr()));
            for (String c : code) {
                tr.toIndexFunction.getBody().add(LuaAst.LuaLiteral(c));
            }
            tr.luaModel.add(tr.toIndexFunction);
        }

        {
            String[] code = {
                "if type(x) == \"number\" then",
                "    x = __wurst_objectIndexMap[x]",
                "end",
                "if type(x) == \"table\" and x.__wurst_boxed_number then",
                "    return x.__wurst_boxed_number",
                "end",
                "return x"
            };

            tr.fromIndexFunction.getParams().add(LuaAst.LuaVariable("x", LuaAst.LuaNoExpr()));
            for (String c : code) {
                tr.fromIndexFunction.getBody().add(LuaAst.LuaLiteral(c));
            }
            tr.luaModel.add(tr.fromIndexFunction);
        }
    }

    /**
     * The sentinel an old-generics int value 0 is stored as (see ExprTranslation.translate(ImCast)),
     * read by every such cast, so a main-chunk local. It stays {@code math.mininteger} rather than a
     * literal: the integer width of the game's Lua need not be the test Lua's 64 bits.
     */
    static LuaVariable createOldGenericsZero(LuaTranslator tr) {
        LuaVariable zero = LuaAst.LuaVariable("__wurst_oldGenericsZero", LuaAst.LuaLiteral("math.mininteger"));
        tr.declareChunkLocal(zero);
        return zero;
    }

    record OldGenericsHelpers(LuaFunction toInt, LuaFunction fromInt) {
    }

    /**
     * The old-generics int casts as functions: nil -> 0, 0 -> sentinel, n -> n, and back. Only a
     * fallback: LuaOldGenericsCasts gives every such cast a variable operand, which is inlined.
     */
    static OldGenericsHelpers createOldGenericsCastFunctions(LuaTranslator tr) {
        String zero = tr.oldGenericsZero().getName();
        LuaFunction toInt = LuaAst.LuaFunction("__wurst_oldGenericsToInt",
            LuaAst.LuaParams(LuaAst.LuaVariable("x", LuaAst.LuaNoExpr())), LuaAst.LuaStatements());
        toInt.getBody().add(LuaAst.LuaLiteral("if x == 0 then return " + zero + " end"));
        toInt.getBody().add(LuaAst.LuaLiteral("return x or 0"));
        tr.luaModel.add(toInt);
        LuaFunction fromInt = LuaAst.LuaFunction("__wurst_oldGenericsFromInt",
            LuaAst.LuaParams(LuaAst.LuaVariable("i", LuaAst.LuaNoExpr())), LuaAst.LuaStatements());
        fromInt.getBody().add(LuaAst.LuaLiteral("if i == " + zero + " then return 0 end"));
        fromInt.getBody().add(LuaAst.LuaLiteral("if i == 0 then return nil end"));
        fromInt.getBody().add(LuaAst.LuaLiteral("return i"));
        tr.luaModel.add(fromInt);
        return new OldGenericsHelpers(toInt, fromInt);
    }

    private static LuaExpr indexedStringLiteral(String bytes) {
        ILconstString value = ILconstString.ofBytes(bytes);
        if (value.isText()) {
            return LuaAst.LuaExprStringVal(value.text());
        }
        // SubString can split a UTF-8 character. Lua's fixed-width byte escapes keep
        // those keys distinct and prevent any adjacent digits from extending an escape.
        String escaped = HexFormat.of().withPrefix("\\x").formatHex(bytes.getBytes(StandardCharsets.ISO_8859_1));
        return LuaAst.LuaLiteral("\"" + escaped + "\"");
    }

    static void createStringIndexFunctions(LuaTranslator tr) {
        // made by the bootstrap, like the object index maps
        LuaVariable map = LuaAst.LuaVariable("__wurst_string_index_map", LuaAst.LuaNoExpr());
        // Reserve the compile-time ids before the first runtime initializer can claim one.
        // The entire ordered mapping is one bootstrap assignment, so a hot reload cannot
        // silently reorder ids in a running map.
        LuaTableFields byString = LuaAst.LuaTableFields();
        LuaTableFields byIndex = LuaAst.LuaTableFields();
        int count = 0;
        for (String bytes : tr.imTr.luaIndexedStringBytes()) {
            count++;
            LuaExpr value = indexedStringLiteral(bytes);
            byString.add(LuaAst.LuaTableExprField(value, LuaAst.LuaExprIntVal(Integer.toString(count))));
            byIndex.add(LuaAst.LuaTableSingleField(value.copy()));
        }
        tr.deferMainInit(LuaAst.LuaAssignment(LuaAst.LuaExprVarAccess(map), LuaAst.LuaTableConstructor(LuaAst.LuaTableFields(
            LuaAst.LuaTableNamedField("counter", LuaAst.LuaExprIntVal(Integer.toString(count))),
            LuaAst.LuaTableNamedField("byString", LuaAst.LuaTableConstructor(byString)),
            LuaAst.LuaTableNamedField("byIndex", LuaAst.LuaTableConstructor(byIndex))
        ))));

        {
            String[] code = {
                "if x == nil then",
                "    return 0",
                "end",
                "if type(x) ~= \"string\" then",
                "    x = tostring(x)",
                "end",
                "local id = __wurst_string_index_map.byString[x]",
                "if id ~= nil then",
                "    return id",
                "end",
                "id = __wurst_string_index_map.counter + 1",
                "__wurst_string_index_map.counter = id",
                "__wurst_string_index_map.byString[x] = id",
                "__wurst_string_index_map.byIndex[id] = x",
                "return id"
            };

            tr.stringToIndexFunction.getParams().add(LuaAst.LuaVariable("x", LuaAst.LuaNoExpr()));
            for (String c : code) {
                tr.stringToIndexFunction.getBody().add(LuaAst.LuaLiteral(c));
            }
            tr.luaModel.add(tr.stringToIndexFunction);
        }

        {
            String[] code = {
                "local id = tonumber(x)",
                "if id == nil then",
                "    return \"\"",
                "end",
                "id = math.tointeger(id)",
                "if id == nil then",
                "    return \"\"",
                "end",
                "local s = __wurst_string_index_map.byIndex[id]",
                "if s == nil then",
                "    return \"\"",
                "end",
                "return s"
            };

            tr.stringFromIndexFunction.getParams().add(LuaAst.LuaVariable("x", LuaAst.LuaNoExpr()));
            for (String c : code) {
                tr.stringFromIndexFunction.getBody().add(LuaAst.LuaLiteral(c));
            }
            tr.luaModel.add(tr.stringFromIndexFunction);
        }
    }

}
