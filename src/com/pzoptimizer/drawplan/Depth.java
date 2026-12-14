package com.pzoptimizer.drawplan;

import com.pzoptimizer.PZOLogger;
import java.lang.invoke.MethodHandle;

public final class Depth {
   static final int NONE = Integer.MIN_VALUE;
   static final boolean ITEM = !"off".equalsIgnoreCase(System.getProperty("pzo.drawPlan.depthpair", ""));
   static boolean on = true;
   private static boolean stoodDown;
   private static int bind;
   private static int pending = Integer.MIN_VALUE;
   private static Object tokState;
   private static int tokNum = -1;
   private static int tokFunc;
   public static long skipped;
   public static long flushed;
   public static long notEligible;
   public static long sent;

   private Depth() {
   }

   private static boolean bind() {
      try {
         if (Depth.D.GL_DEPTH == null) {
            throw new IllegalStateException("no handles");
         }

         bind = 1;
         PZOLogger.info("APPLIED DrawPlan depthpair: depth state bound");
      } catch (Throwable var2) {
         bind = -1;
         Throwable var1 = var2.getCause() == null ? var2 : var2.getCause();
         PZOLogger.info("SKIPPED DrawPlan depthpair: the depth state could not bind (" + var1 + "); every pair is sent as stock");
      }

      return bind == 1;
   }

   private static void fail(Throwable var0) {
      bind = -1;
      pending = Integer.MIN_VALUE;
      tokNum = -1;
      Hook.errors.increment();
      PZOLogger.info("DrawPlan depthpair switched off after a failure (" + var0 + "); every pair is sent as stock from now on");
   }

   private static Object drawState() throws Throwable {
      return (Object)Depth.D.ACTIVE.invokeExact((Object)(Object)Depth.D.SPR_STATES.invokeExact((Object)(Object)Depth.D.SPR_INSTANCE.invokeExact()));
   }

   static void newFrame() {
      stoodDown = false;
      pending = Integer.MIN_VALUE;
      tokNum = -1;
   }

   static void standDown() {
      stoodDown = true;
   }

   public static int in(int var0) {
      pending = Integer.MIN_VALUE;
      if (on && !stoodDown && DrawPlanPatch.active() && bind >= 0) {
         try {
            if (bind == 0 && !bind()) {
               return var0;
            } else if (tokNum < 0) {
               notEligible++;
               return var0;
            } else {
               Object var1 = drawState();
               if (var1 == tokState
                  && (int)Depth.D.NUM.invokeExact((Object)var1) == tokNum
                  && (int)Depth.D.IVAL.invokeExact((Object)Depth.D.FUNC_V) == tokFunc
                  && !(boolean)Depth.D.DIRTY.invokeExact((Object)Depth.D.FUNC)
                  && !(boolean)Depth.D.BVAL.invokeExact((Object)Depth.D.MASK_V)
                  && !(boolean)Depth.D.DIRTY.invokeExact((Object)Depth.D.MASK)
                  && (boolean)Depth.D.BVAL.invokeExact((Object)Depth.D.TEST_V)
                  && !(boolean)Depth.D.DIRTY.invokeExact((Object)Depth.D.TEST)) {
                  pending = var0;
                  return tokFunc;
               } else {
                  tokNum = -1;
                  notEligible++;
                  return var0;
               }
            }
         } catch (Throwable var2) {
            fail(var2);
            return var0;
         }
      } else {
         return var0;
      }
   }

   static void flush() {
      if (pending != Integer.MIN_VALUE) {
         int var0 = pending;
         pending = Integer.MIN_VALUE;
         tokNum = -1;
         flushed++;
         try {
            Depth.D.GL_DEPTH.invokeExact(var0);
         } catch (Throwable failure) {
            throw (RuntimeException) Hook.sneaky(failure);
         }
      }
   }

   public static int out(int var0) {
      if (pending != Integer.MIN_VALUE) {
         pending = Integer.MIN_VALUE;
         skipped++;
         return tokFunc;
      }

      if (on && !stoodDown && DrawPlanPatch.active() && bind > 0) {
         try {
            boolean var1 = (boolean)Depth.D.DIRTY.invokeExact((Object)Depth.D.FUNC) || (int)Depth.D.IVAL.invokeExact((Object)Depth.D.FUNC_V) != var0;

            if (var1) {
               Object var2 = drawState();
               tokState = var2;
               tokNum = (int)Depth.D.NUM.invokeExact((Object)var2) + 1;
               tokFunc = var0;
               sent++;
            } else {
               tokNum = -1;
            }

            return var0;
         } catch (Throwable var3) {
            fail(var3);
            return var0;
         }
      } else {
         tokNum = -1;
         return var0;
      }
   }

   static final class D {
      static final MethodHandle GL_DEPTH;
      static final MethodHandle SPR_INSTANCE;
      static final MethodHandle SPR_STATES;
      static final MethodHandle ACTIVE;
      static final MethodHandle NUM;
      static final MethodHandle IVAL;
      static final MethodHandle BVAL;
      static final MethodHandle DIRTY;
      static final Object FUNC;
      static final Object FUNC_V;
      static final Object MASK;
      static final Object MASK_V;
      static final Object TEST;
      static final Object TEST_V;

      static {
         try {
            Patcher.Names var0 = Hook.names;
            GL_DEPTH = Hook.stat(var0.get("gl.class"), var0.get("gl.depthFunc"), "(I)V");
            SPR_INSTANCE = Hook.staticGetter(var0.get("sprites.class"), var0.get("sprites.instance"), Object.class);
            SPR_STATES = Hook.getter(var0.get("sprites.class"), var0.get("sprites.states"), Object.class);
            ACTIVE = Hook.virt(var0.get("states.class"), var0.get("states.active"), var0.get("states.active.desc"));
            NUM = Hook.getter(var0.get("gstate.class"), var0.get("gstate.num"), int.class);
            String var1 = var0.get("glstate.class");
            String var2 = var0.get("ostate.class");
            MethodHandle var3 = Hook.getter(var2, var0.get("ostate.value"), Object.class);
            DIRTY = Hook.getter(var2, var0.get("ostate.dirty"), boolean.class);
            IVAL = Hook.getter(var0.get("ival.class"), var0.get("ival.value"), int.class);
            BVAL = Hook.getter(var0.get("bval.class"), var0.get("bval.value"), boolean.class);
            FUNC = (Object)Hook.staticGetter(var1, var0.get("glstate.func"), Object.class).invokeExact();
            MASK = (Object)Hook.staticGetter(var1, var0.get("glstate.mask"), Object.class).invokeExact();
            TEST = (Object)Hook.staticGetter(var1, var0.get("glstate.test"), Object.class).invokeExact();
            FUNC_V = (Object)var3.invokeExact((Object)FUNC);
            MASK_V = (Object)var3.invokeExact((Object)MASK);
            TEST_V = (Object)var3.invokeExact((Object)TEST);
            if (FUNC_V == null || MASK_V == null || TEST_V == null) {
               throw new IllegalStateException("no tracked value object");
            }
         } catch (Throwable var4) {
            throw new ExceptionInInitializerError(var4);
         }
      }
   }
}
