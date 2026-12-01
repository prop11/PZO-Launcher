package fjc;

import se.krka.kahlua.integration.annotations.LuaMethod;

public class Owner {
    @LuaMethod(name = "fjcGlobal", global = true)
    public int fjcGlobal(int a) { return a + 1; }

    @LuaMethod(name = "fjcGlobalStr", global = true)
    public String fjcGlobalStr(String s) { return "<" + s + ">"; }

    @LuaMethod(name = "fjcGlobalOver", global = true)
    public String over(double a) { return "global double"; }

    @LuaMethod(name = "fjcGlobalOver", global = true)
    public String over(String a) { return "global string"; }
}
