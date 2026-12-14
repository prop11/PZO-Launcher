package com.pzoptimizer.drawplan;

import com.pzoptimizer.PZOLogger;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

final class Reader {
   private static volatile Job pending;
   private static Thread daemon;
   private static volatile boolean failed;
   private static volatile long sink;

   private Reader() {}

   static void published(Plan[] plans, int count, int lowLevel, int highLevel, int player) {
      if (failed) return;
      if (daemon == null) {
         daemon = new Thread(Reader::loop, "PZO DrawPlan Reader");
         daemon.setDaemon(true);
         daemon.start();
      }
      pending = new Job(plans, count, highLevel - lowLevel + 1, player);
      LockSupport.unpark(daemon);
   }

   static void stop() {
      pending = null;
   }

   static void passStarts() {
      if (daemon != null) LockSupport.unpark(daemon);
   }

   private static void loop() {
      var scratch = new Scratch();
      int[] counts = new int[2];
      while (!failed) {
         var job = pending;
         if (job == null || job.done) {
            LockSupport.park();
            continue;
         }
         try {
            for (int level = 0; level < job.levels && pending == job; level++) {
               for (int index = 0; index < job.count && pending == job; index++) {
                  Plan plan = job.plans[index];
                  while (!plan.done && !Hook.cancel && pending == job) LockSupport.parkNanos(20_000);
                  if (!plan.done || pending != job) continue;
                  counts[0] = counts[1] = 0;
                  try {
                     take(scratch, plan, level, counts);
                     sink += stages(scratch, counts[0], counts[1], job.player);
                  } finally {
                     scratch.clear(counts[0], counts[1]);
                  }
               }
            }
         } catch (Throwable failure) {
            failed = true;
            PZOLogger.info("DrawPlan cache reader disabled: " + failure);
         } finally {
            job.done = true;
         }
      }
   }

   private static final class Job {
      final Plan[] plans;
      final int count, levels, player;
      boolean done;

      Job(Plan[] plans, int count, int levels, int player) {
         this.plans = plans;
         this.count = count;
         this.levels = levels;
         this.player = player;
      }
   }

   private static int touch(Object var0) {
      return var0 != null && var0.getClass() == Reader.class ? 1 : 0;
   }

   static long stages(Reader.Scratch var0, int var1, int var2, int var3) throws Throwable {
      long var4 = 0L;

      for (int var6 = 0; var6 < var1; var6++) {
         Object var7 = var0.sq[var6];
         if (var7 != null) {
            var0.sqList[var6] = (Object)Hook.B.SQ_OBJECTS.invokeExact((Object)var7);
            if (Reader.F.SQ_LIGHT != null) {
               var0.sqInfo[var6] = (Object[])Reader.F.SQ_LIGHT.invokeExact((Object)var7);
            }

            if (Reader.F.SQ_CUT != null) {
               var0.sqCut[var6] = (byte[])Reader.F.SQ_CUT.invokeExact((Object)var7);
            }

            if (Reader.F.SQ_LIGHTING != null) {
               var0.sqLighting[var6] = (Object[])Reader.F.SQ_LIGHTING.invokeExact((Object)var7);
            }

            if (Reader.F.SQ_WATER != null) {
               var4 += touch((Object)Reader.F.SQ_WATER.invokeExact((Object)var7));
            }

            if (Reader.F.SQ_PROPS != null) {
               var4 += touch((Object)Reader.F.SQ_PROPS.invokeExact((Object)var7));
            }
         }
      }

      for (int var12 = 0; var12 < var2; var12++) {
         Object var21 = var0.ob[var12];
         if (var21 != null) {
            var0.obInfos[var12] = (Object[])Hook.B.OBJ_INFO.invokeExact((Object)var21);
            if (Reader.F.OB_SPRITE != null) {
               var0.obSprite[var12] = (Object)Reader.F.OB_SPRITE.invokeExact((Object)var21);
            }

            if (Reader.F.OB_ALPHA != null) {
               var0.obAlpha[var12] = (float[])Reader.F.OB_ALPHA.invokeExact((Object)var21);
            }

            if (Reader.F.OB_TARGET != null) {
               var0.obTarget[var12] = (float[])Reader.F.OB_TARGET.invokeExact((Object)var21);
            }

            if (Reader.F.OB_CULLED != null && (boolean)Reader.F.OB_CULLED.invokeExact((Object)var21)) {
               var4++;
            }

            if (Reader.F.OB_ATTACHED != null) {
               var4 += touch((Object)Reader.F.OB_ATTACHED.invokeExact((Object)var21));
            }

            if (Reader.F.OB_WIND != null) {
               var4 += touch((Object)Reader.F.OB_WIND.invokeExact((Object)var21));
            }

            if (Reader.F.OB_DIR != null && (Object)Reader.F.OB_DIR.invokeExact((Object)var21) != null) {
               var4++;
            }
         }
      }

      for (int var13 = 0; var13 < var1; var13++) {
         var4 += touch(var0.sqList[var13]);
         Object[] var22 = var0.sqInfo[var13];
         if (var22 != null && var3 < var22.length) {
            var0.sqLight[var13] = var22[var3];
         }

         byte[] var8 = var0.sqCut[var13];
         if (var8 != null && var3 < var8.length) {
            var4 += var8[var3];
         }

         Object[] var9 = var0.sqLighting[var13];
         if (var9 != null && var3 < var9.length) {
            var0.sqLit[var13] = var9[var3];
         }
      }

      for (int var14 = 0; var14 < var2; var14++) {
         Object[] var23 = var0.obInfos[var14];
         if (var23 != null && var3 < var23.length) {
            var0.obInfo[var14] = var23[var3];
         }

         float[] var30 = var0.obAlpha[var14];
         float[] var34 = var0.obTarget[var14];
         if (var30 != null && var3 < var30.length) {
            var4 += Float.floatToRawIntBits(var30[var3]);
         }

         if (var34 != null && var3 < var34.length) {
            var4 += Float.floatToRawIntBits(var34[var3]);
         }

         Object var10 = var0.obSprite[var14];
         if (var10 != null) {
            if (Reader.F.SP_ANIM != null) {
               var0.spAnim[var14] = (Object)Reader.F.SP_ANIM.invokeExact((Object)var10);
            }

            if (Reader.F.SP_DEPTH != null) {
               var0.spDepth[var14] = (Object)Reader.F.SP_DEPTH.invokeExact((Object)var10);
            }

            if (Reader.F.SP_DEF != null) {
               var0.spDef[var14] = (Object)Reader.F.SP_DEF.invokeExact((Object)var10);
            }

            if (Reader.F.SP_TEX != null) {
               var0.spTex[var14] = (Object)Reader.F.SP_TEX.invokeExact((Object)var10);
            }

            if (Reader.F.SP_PROPS != null) {
               var4 += touch((Object)Reader.F.SP_PROPS.invokeExact((Object)var10));
            }

            if (Reader.F.SP_TYPE != null && (Object)Reader.F.SP_TYPE.invokeExact((Object)var10) != null) {
               var4++;
            }

            if (Reader.F.SP_FLAGS != null) {
               var4 += (int)Reader.F.SP_FLAGS.invokeExact((Object)var10);
            }
         }
      }

      for (int var15 = 0; var15 < var1; var15++) {
         Object var24 = var0.sqLight[var15];
         if (var24 != null) {
            var4 += Reader.F.CO_R != null ? Float.floatToRawIntBits((float)Reader.F.CO_R.invokeExact((Object)var24)) : touch(var24);
         }

         var4 += touch(var0.sqLit[var15]);
      }

      for (int var16 = 0; var16 < var2; var16++) {
         Object var25 = var0.obInfo[var16];
         if (var25 != null && (Object)Hook.B.INFO_LAYER.invokeExact((Object)var25) != null) {
            var4++;
         }

         Object var31 = var0.spAnim[var16];
         if (var31 != null) {
            if (Reader.F.AN_FRAMES != null) {
               var0.anFrames[var16] = (Object[])Reader.F.AN_FRAMES.invokeExact((Object)var31);
            }

            if (Reader.F.AN_LIST != null) {
               var0.anList[var16] = (Object)Reader.F.AN_LIST.invokeExact((Object)var31);
            }
         }

         Object var35 = var0.spDepth[var16];
         if (var35 != null) {
            var4 += Reader.F.TD_EMPTY != null ? ((boolean)Reader.F.TD_EMPTY.invokeExact((Object)var35) ? 1 : 0) : touch(var35);
         }

         Object var38 = var0.spDef[var16];
         if (var38 != null) {
            var4 += Reader.F.DEF_FRAME != null ? Float.floatToRawIntBits((float)Reader.F.DEF_FRAME.invokeExact((Object)var38)) : touch(var38);
         }

         Object var11 = var0.spTex[var16];
         if (var11 != null) {
            if (Reader.F.TX_WIDTH != null) {
               var4 += (int)Reader.F.TX_WIDTH.invokeExact((Object)var11);
            }

            if (Reader.F.TX_DATA != null) {
               var4 += touch((Object)Reader.F.TX_DATA.invokeExact((Object)var11));
            }

            if (Reader.F.AS_PRIV != null) {
               var0.txPriv2[var16] = (Object)Reader.F.AS_PRIV.invokeExact((Object)var11);
            }
         }
      }

      if (Reader.F.FR_DIRS == null) {
         return var4;
      }

      for (int var17 = 0; var17 < var2; var17++) {
         var4 += touch(var0.anList[var17]);
         Object[] var26 = var0.anFrames[var17];
         Object var32 = var26 != null && var26.length > 0 ? var26[0] : null;
         if (var32 != null) {
            var0.frDirs[var17] = (Object[])Reader.F.FR_DIRS.invokeExact((Object)var32);
         }

         Object var36 = var0.txPriv2[var17];
         if (var36 != null && Reader.F.PV_STATE != null && (Object)Reader.F.PV_STATE.invokeExact((Object)var36) != null) {
            var4++;
         }
      }

      for (int var18 = 0; var18 < var2; var18++) {
         Object[] var27 = var0.frDirs[var18];
         if (var27 != null) {
            Object var33 = null;

            for (int var37 = 0; var37 < var27.length && var33 == null; var37++) {
               var33 = var27[var37];
            }

            var0.frTex[var18] = var33 == var0.spTex[var18] ? null : var33;
         }
      }

      for (int var19 = 0; var19 < var2; var19++) {
         Object var28 = var0.frTex[var19];
         if (var28 != null) {
            if (Reader.F.TX_WIDTH != null) {
               var4 += (int)Reader.F.TX_WIDTH.invokeExact((Object)var28);
            }

            if (Reader.F.TX_DATA != null) {
               var4 += touch((Object)Reader.F.TX_DATA.invokeExact((Object)var28));
            }

            if (Reader.F.AS_PRIV != null) {
               var0.txPriv[var19] = (Object)Reader.F.AS_PRIV.invokeExact((Object)var28);
            }
         }
      }

      if (Reader.F.PV_STATE != null) {
         for (int var20 = 0; var20 < var2; var20++) {
            Object var29 = var0.txPriv[var20];
            if (var29 != null && (Object)Reader.F.PV_STATE.invokeExact((Object)var29) != null) {
               var4++;
            }
         }
      }

      return var4;
   }

   private static int take(Reader.Scratch var0, Plan var1, int var2, int[] var3) {
      byte[] var4 = var1.kind;
      int[] var5 = var1.sqFrom;
      int[] var6 = var1.sqTo;
      if (var2 >= 0 && var2 < var1.nLev && var2 < var4.length && var2 < var5.length && var2 < var6.length && var4[var2] == 3) {
         Object[] var7 = var1.sq;
         Object[] var8 = var1.objs;
         int[] var9 = var1.sqObj;
         int[] var10 = var1.sqT;
         int[] var11 = var1.sqSE;
         int[] var12 = var1.sqO;
         int var13 = Math.min(var6[var2], Math.min(var7.length, Math.min(var9.length, Math.min(var10.length, Math.min(var11.length, var12.length)))));
         int var14 = var3[0];
         int var15 = var3[1];

         for (int var16 = Math.max(0, var5[var2]); var16 < var13 && var14 < 256; var16++) {
            var0.sq[var14++] = var7[var16];
            int var17 = var9[var16];
            int var18 = Math.min(var8.length, var17 + var10[var16] + var11[var16] + var12[var16]);

            for (int var19 = Math.max(0, var17); var19 < var18 && var15 < 256; var19++) {
               var0.ob[var15++] = var8[var19];
            }
         }

         var3[0] = var14;
         var3[1] = var15;
         return var15;
      } else {
         return var3[1];
      }
   }

   static final class F {
      static final MethodHandle SQ_LIGHT;
      static final MethodHandle SQ_CUT;
      static final MethodHandle SQ_LIGHTING;
      static final MethodHandle SQ_WATER;
      static final MethodHandle SQ_PROPS;
      static final MethodHandle OB_SPRITE;
      static final MethodHandle OB_ALPHA;
      static final MethodHandle OB_TARGET;
      static final MethodHandle OB_CULLED;
      static final MethodHandle OB_ATTACHED;
      static final MethodHandle OB_WIND;
      static final MethodHandle OB_DIR;
      static final MethodHandle SP_ANIM;
      static final MethodHandle SP_DEPTH;
      static final MethodHandle SP_DEF;
      static final MethodHandle SP_TEX;
      static final MethodHandle SP_PROPS;
      static final MethodHandle SP_TYPE;
      static final MethodHandle SP_FLAGS;
      static final MethodHandle AN_FRAMES;
      static final MethodHandle AN_LIST;
      static final MethodHandle FR_DIRS;
      static final MethodHandle TX_WIDTH;
      static final MethodHandle TX_DATA;
      static final MethodHandle AS_PRIV;
      static final MethodHandle PV_STATE;
      static final MethodHandle CO_R;
      static final MethodHandle TD_EMPTY;
      static final MethodHandle DEF_FRAME;
      static final int BOUND;
      static final int ASKED;
      static final String MISSING;

      static {
         int[] var0 = new int[2];
         StringBuilder var1 = new StringBuilder();
         SQ_LIGHT = opt("square.class", "reader.square.lightInfo", Object[].class, var0, var1);
         SQ_CUT = opt("square.class", "reader.square.cutaway", byte[].class, var0, var1);
         SQ_LIGHTING = opt("square.class", "reader.square.lighting", Object[].class, var0, var1);
         SQ_WATER = opt("square.class", "reader.square.water", Object.class, var0, var1);
         SQ_PROPS = opt("square.class", "reader.square.properties", Object.class, var0, var1);
         OB_SPRITE = opt("object.class", "reader.object.sprite", Object.class, var0, var1);
         OB_ALPHA = opt("object.class", "reader.object.alpha", float[].class, var0, var1);
         OB_TARGET = opt("object.class", "reader.object.targetAlpha", float[].class, var0, var1);
         OB_CULLED = opt("object.class", "reader.object.culled", boolean.class, var0, var1);
         OB_ATTACHED = opt("object.class", "reader.object.attached", Object.class, var0, var1);
         OB_WIND = opt("object.class", "reader.object.wind", Object.class, var0, var1);
         OB_DIR = opt("object.class", "reader.object.dir", Object.class, var0, var1);
         SP_ANIM = opt("reader.sprite.class", "reader.sprite.anim", Object.class, var0, var1);
         SP_DEPTH = opt("reader.sprite.class", "reader.sprite.depthTexture", Object.class, var0, var1);
         SP_DEF = opt("reader.sprite.class", "reader.sprite.def", Object.class, var0, var1);
         SP_TEX = opt("reader.sprite.class", "reader.sprite.texture", Object.class, var0, var1);
         SP_PROPS = opt("reader.sprite.class", "reader.sprite.properties", Object.class, var0, var1);
         SP_TYPE = opt("reader.sprite.class", "reader.sprite.tileType", Object.class, var0, var1);
         SP_FLAGS = opt("reader.sprite.class", "reader.sprite.depthFlags", int.class, var0, var1);
         AN_FRAMES = opt("reader.anim.class", "reader.anim.framesArray", Object[].class, var0, var1);
         AN_LIST = opt("reader.anim.class", "reader.anim.frames", Object.class, var0, var1);
         FR_DIRS = opt("reader.frame.class", "reader.frame.directions", Object[].class, var0, var1);
         TX_WIDTH = opt("reader.texture.class", "reader.texture.widthOrig", int.class, var0, var1);
         TX_DATA = opt("reader.texture.class", "reader.texture.data", Object.class, var0, var1);
         AS_PRIV = opt("reader.asset.class", "reader.asset.priv", Object.class, var0, var1);
         PV_STATE = opt("reader.priv.class", "reader.priv.state", Object.class, var0, var1);
         CO_R = opt("reader.color.class", "reader.color.r", float.class, var0, var1);
         TD_EMPTY = opt("reader.depth.class", "reader.depth.empty", boolean.class, var0, var1);
         DEF_FRAME = opt("reader.def.class", "reader.def.frame", float.class, var0, var1);
         BOUND = var0[0];
         ASKED = var0[1];
         MISSING = var1.toString();
      }

      private static MethodHandle opt(String var0, String var1, Class<?> var2, int[] var3, StringBuilder var4) {
         var3[1]++;

         try {
            Patcher.Names var5 = Hook.names;
            String var6 = var5.p.getProperty(var0);
            String var7 = var5.p.getProperty(var1);
            if (var6 != null && var7 != null && !var6.trim().isEmpty() && !var7.trim().isEmpty()) {
               MethodHandle var8 = Hook.getter(var6.trim(), var7.trim(), var2);
               var3[0]++;
               return var8;
            } else {
               throw new IllegalStateException("no name");
            }
         } catch (Throwable var9) {
            if (var4.length() > 0) {
               var4.append(", ");
            }

            var4.append(var1);
            return null;
         }
      }
   }

   static final class Scratch {
      final Object[] sq = new Object[256];
      final Object[] sqList = new Object[256];
      final Object[] sqLight = new Object[256];
      final Object[] sqLit = new Object[256];
      final Object[][] sqInfo = new Object[256][];
      final Object[][] sqLighting = new Object[256][];
      final byte[][] sqCut = new byte[256][];
      final Object[] ob = new Object[256];
      final Object[] obSprite = new Object[256];
      final Object[] obInfo = new Object[256];
      final Object[] spAnim = new Object[256];
      final Object[] spDepth = new Object[256];
      final Object[] spDef = new Object[256];
      final Object[] spTex = new Object[256];
      final Object[] anList = new Object[256];
      final Object[] frTex = new Object[256];
      final Object[] txPriv = new Object[256];
      final Object[] txPriv2 = new Object[256];
      final Object[][] obInfos = new Object[256][];
      final Object[][] anFrames = new Object[256][];
      final Object[][] frDirs = new Object[256][];
      final float[][] obAlpha = new float[256][];
      final float[][] obTarget = new float[256][];
      long sink;

      void clear(int var1, int var2) {
         for (int var3 = 0; var3 < var1; var3++) {
            this.sq[var3] = this.sqList[var3] = this.sqLight[var3] = this.sqLit[var3] = null;
            this.sqInfo[var3] = null;
            this.sqLighting[var3] = null;
            this.sqCut[var3] = null;
         }

         for (int var4 = 0; var4 < var2; var4++) {
            this.ob[var4] = this.obSprite[var4] = this.obInfo[var4] = this.spAnim[var4] = this.spDepth[var4] = this.spDef[var4] = this.spTex[var4] = this.anList[var4] = this.frTex[var4] = this.txPriv[var4] = this.txPriv2[var4] = null;
            this.obInfos[var4] = null;
            this.anFrames[var4] = null;
            this.frDirs[var4] = null;
            this.obAlpha[var4] = null;
            this.obTarget[var4] = null;
         }
      }
   }
}
