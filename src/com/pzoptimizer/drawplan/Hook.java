package com.pzoptimizer.drawplan;

import com.pzoptimizer.PZOLogger;
import com.pzoptimizer.FrameWorkers;
import com.pzoptimizer.GameThreadPatches;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

public final class Hook {
   public static volatile boolean on;
   static final Patcher.Names names = DrawPlanPatch.names();
   static volatile boolean cancel;
   static final int MIN_CHUNKS = Math.max(1, Integer.getInteger("pzo.drawPlan.minChunks", 6));
   static final long LONG_WAIT_NS = Math.max(50L, Long.getLong("pzo.drawPlan.longWaitUs", 1000L)) * 1000L;
   static final int ERROR_LIMIT = 8;
   static final long UNIT_NS = Math.max(100L, Math.min(1500L, Long.getLong("pzo.drawPlan.unitUs", 1000L))) * 1000L;
   static final boolean BACKOFF = !"off".equalsIgnoreCase(System.getProperty("pzo.drawPlan.backoff", ""));
   static final boolean NETLOSS = !"off".equalsIgnoreCase(System.getProperty("pzo.drawPlan.netloss", ""));
   static final int NETLOSS_WINDOW = Math.max(8, Integer.getInteger("pzo.drawPlan.netlossWindow", 240));
   static final int NETLOSS_BACK = Math.max(1, Integer.getInteger("pzo.drawPlan.netlossBack", 3600));
   static final long NETLOSS_MARGIN_NS = Math.max(0L, Long.getLong("pzo.drawPlan.netlossMarginUs", 20L)) * 1000L;
   private static long passForkNs;
   private static long nlGainNs;
   private static int nlPasses;
   static final int LOW_EARLY = 8;
   static final int STAND_BACK = 30;
   static final int REARM = 4;
   static final int LOW_RUN = Math.max(8, Integer.getInteger("pzo.drawPlan.lowRun", 512));
   private static Plan[] plans = new Plan[0];
   private static final Hook.In IN = new Hook.In();
   private static volatile int nChunks;
   private static volatile int nUnits;
   private static final ThreadLocal<Plan.Scratch> scratch = ThreadLocal.withInitial(Plan.Scratch::new);
   private static int bind;
   private static int cursor;
   private static int backoff;
   private static int lowStreak;
   private static int seenLo = Integer.MAX_VALUE;
   private static int seenHi = Integer.MIN_VALUE;
   private static int passLo;
   private static int passHi;
   private static int errorCount;
   private static int drawThrows;
   private static int earlyBackoff;
   private static int earlyStreak;
   private static boolean flying;
   private static boolean ready;
   private static boolean stopped;
   private static boolean released = true;
   private static boolean spared;
   private static FrameWorkers.Job buildJob;
   private static long forkAt;
   private static long estWorkNs = 200000L;
   public static long passes;
   public static long forks;
   public static long skipSmall;
   public static long skipBackoff;
   public static long skipNoPool;
   public static long skipRefused;
   public static long skipChunkHandoff;
   public static long chunksSeen;
   public static long chunksPlanned;
   public static long chunksNotDone;
   public static long levelsPlan;
   public static long levelsEmpty;
   public static long levelsOff;
   public static long levelsStock;
   public static long levelsStale;
   public static long squaresPlan;
   public static long squaresStock;
   public static long objectsDrawn;
   public static long objectsLeft;
   public static long outlineStock;
   public static long forkNs;
   public static long joinNs;
   public static long joinMaxNs;
   private static long forkMaxNs;
   private static long slowSetupBackoffs;
   public static long longWaits;
   public static long workerNs;
   public static long windowNs;
   public static long lowPasses;
   public static long lowBackoffs;
   public static long sparedForks;
   public static long sparedChunks;
   public static long netLossWindows;
   public static long netLossBackoffs;
   public static long netLossLastUs;
   static final LongAdder errors = new LongAdder();
   static final LongAdder buildFails = new LongAdder();
   static final LongAdder attempts = new LongAdder();
   static final LongAdder slowUnits = new LongAdder();
   private static boolean inGame;
   private static boolean drew;
   private static int step;
   static int handOverSquare = -1;
   static int handOverStep = -1;

   private Hook() {
   }

   static boolean netLoss(long var0, int var2, long var3) {
      return var2 > 0 && var0 < -var3 * var2;
   }

   static <T extends Throwable> T sneaky(Throwable var0) throws T {
      throw (T) var0;
   }

   static ClassLoader loader() {
      return Hook.class.getClassLoader();
   }

   static Class<?> cls(String var0) throws ClassNotFoundException {
      return Class.forName(var0.replace('/', '.'), false, loader());
   }

   static MethodType generic(MethodType var0) {
      Class[] var1 = var0.parameterArray();

      for (int var2 = 0; var2 < var1.length; var2++) {
         if (!var1[var2].isPrimitive()) {
            var1[var2] = Object.class;
         }
      }

      Class var3 = var0.returnType();
      if (!var3.isPrimitive()) {
         var3 = Object.class;
      }

      return MethodType.methodType(var3, var1);
   }

   static MethodHandle virt(String var0, String var1, String var2) throws Throwable {
      Class var3 = cls(var0);
      MethodHandle var4 = MethodHandles.privateLookupIn(var3, MethodHandles.lookup())
         .findVirtual(var3, var1, MethodType.fromMethodDescriptorString(var2, loader()));
      return var4.asType(generic(var4.type()));
   }

   static MethodHandle priv(String var0, String var1, String var2) throws Throwable {
      Class var3 = cls(var0);
      MethodHandle var4 = MethodHandles.privateLookupIn(var3, MethodHandles.lookup())
         .findSpecial(var3, var1, MethodType.fromMethodDescriptorString(var2, loader()), var3);
      return var4.asType(generic(var4.type()));
   }

   static MethodHandle stat(String var0, String var1, String var2) throws Throwable {
      Class var3 = cls(var0);
      MethodHandle var4 = MethodHandles.privateLookupIn(var3, MethodHandles.lookup())
         .findStatic(var3, var1, MethodType.fromMethodDescriptorString(var2, loader()));
      return var4.asType(generic(var4.type()));
   }

   static MethodHandle getter(String var0, String var1, Class<?> var2) throws Throwable {
      Class var3 = cls(var0);
      Field var4 = var3.getDeclaredField(var1);
      var4.setAccessible(true);
      MethodHandle var5 = MethodHandles.privateLookupIn(var3, MethodHandles.lookup()).unreflectGetter(var4);
      return var5.asType(MethodType.methodType(var2, Object.class));
   }

   static MethodHandle setter(String var0, String var1, Class<?> var2) throws Throwable {
      Class var3 = cls(var0);
      Field var4 = var3.getDeclaredField(var1);
      var4.setAccessible(true);
      MethodHandle var5 = MethodHandles.privateLookupIn(var3, MethodHandles.lookup()).unreflectSetter(var4);
      return var5.asType(MethodType.methodType(void.class, Object.class, var2));
   }

   static MethodHandle staticGetter(String var0, String var1, Class<?> var2) throws Throwable {
      Class var3 = cls(var0);
      Field var4 = var3.getDeclaredField(var1);
      var4.setAccessible(true);
      MethodHandle var5 = MethodHandles.privateLookupIn(var3, MethodHandles.lookup()).unreflectGetter(var4);
      return var5.asType(MethodType.methodType(var2));
   }

   static MethodHandle staticSetter(String var0, String var1, Class<?> var2) throws Throwable {
      Class var3 = cls(var0);
      Field var4 = var3.getDeclaredField(var1);
      var4.setAccessible(true);
      MethodHandle var5 = MethodHandles.privateLookupIn(var3, MethodHandles.lookup()).unreflectSetter(var4);
      return var5.asType(MethodType.methodType(void.class, var2));
   }

   private static boolean bound() {
      if (bind == 0) {
         try {
            if (Hook.B.CELL_PPD == null || Hook.S.STOCK_LEVEL == null) {
               throw new IllegalStateException("no handles");
            }

            bind = 1;
            PZOLogger.info("APPLIED DrawPlan: plan path bound (" + Patcher.Names.KEYS.length + " names)");
         } catch (Throwable var2) {
            bind = -1;
            on = false;
            Throwable var1 = var2.getCause() == null ? var2 : var2.getCause();
            PZOLogger.info("SKIPPED DrawPlan: the plan path could not bind (" + var1 + "); stock draw from now on");
         }
      }

      return bind == 1;
   }

   public static void fork(Object var0, int cell) {
      Depth.newFrame();
      if (on && DrawPlanPatch.active() && !DrawPlanPatch.standDownForView()) {
         try {
            if (flying) {
               join();
      TileReplay.commitPending();
            }

            ready = false;
            passes++;
            if ((passes & 2047) == 0) recordStats();
            if (!bound()) {
               return;
            }

            releasePlans();
            if (seenLo <= seenHi) {
               passLo = Math.max(-32, seenLo);
               passHi = Math.min(31, seenHi);
            } else {
               passLo = 0;
               passHi = -1;
            }

            seenLo = Integer.MAX_VALUE;
            seenHi = Integer.MIN_VALUE;
            if (passHi < passLo) {
               return;
            }

            Object[] player = (Object[])Hook.B.CELL_PPD.invokeExact((Object)var0);
            ArrayList playerData = (ArrayList)(Object)Hook.B.PPD_CHUNKS.invokeExact((Object)player[cell]);
            int chunks = playerData.size();
            chunksSeen += chunks;
            if (chunks < MIN_CHUNKS) {
               skipSmall++;
               return;
            }

            boolean chunkCount = longRun();
            if (!chunkCount) {
               earlyBackoff = backoff;
               earlyStreak = lowStreak;
            }

            boolean extendedBackoff = chunkCount && earlyBackoff > 0;
            if (extendedBackoff) {
               earlyBackoff--;
            }

            if (backoff > 0) {
               backoff--;
               skipBackoff++;
               Depth.standDown();
               return;
            }

            long start = System.nanoTime();
            if (GameThreadPatches.recentHeavyHandoff(start)) {
               // I leave the render budget to stock while the main thread integrates chunks.
               skipChunkHandoff++;
               Depth.standDown();
               recordBackoff("chunk handoff", 0, 0);
               return;
            }

            int workerCount = FrameWorkers.workerCount();
            if (workerCount < 1) {
                skipNoPool++;
                return;
            }

            Object var10 = (Object)Hook.B.CAM_FS.invokeExact();
            IN.player = cell;
            IN.zLo = passLo;
            IN.zHi = passHi;
            IN.offX = (float)Hook.B.FS_OFFX.invokeExact((Object)var10);
            IN.offY = (float)Hook.B.FS_OFFY.invokeExact((Object)var10);
            IN.width = (int)Hook.B.FS_WIDTH.invokeExact((Object)var10);
            IN.height = (int)Hook.B.FS_HEIGHT.invokeExact((Object)var10);
            Object camera = (Object)Hook.B.WORLD_INSTANCE.invokeExact();
            Object world = (Object)Hook.B.WORLD_META.invokeExact((Object)camera);
            IN.worldRight = (int)Hook.B.META_MAXX.invokeExact((Object)world) * 256;
            if (plans.length < chunks) {
               Plan[] meta = new Plan[Math.max(chunks, plans.length * 2)];
               System.arraycopy(plans, 0, meta, 0, plans.length);

               for (int expanded = plans.length; expanded < meta.length; expanded++) {
                  meta[expanded] = new Plan();
               }

               plans = meta;
            }

            for (int var16 = 0; var16 < chunks; var16++) {
               plans[var16].reset(playerData.get(var16));
            }

            released = false;
            IN.water = Water.fork();
            cancel = false;
            nChunks = chunks;
            nUnits = Math.min(chunks, workerCount * 3);
            TileReplay.beginFrame(var0, cell, IN.offX, IN.offY);
            cursor = 0;
            buildJob = FrameWorkers.submit(nUnits, Hook::buildRange);

            flying = true;
            stopped = false;
            ready = true;
            spared = extendedBackoff;
            if (extendedBackoff) {
               sparedForks++;
            }

            Reader.published(plans, chunks, passLo, passHi, cell);
            forkAt = System.nanoTime();
            forks++;
            passForkNs = forkAt - start;
            forkNs = forkNs + passForkNs;
            forkMaxNs = Math.max(forkMaxNs, passForkNs);
         } catch (Throwable index) {
            fail(index);
         }
      }
   }

   private static void buildRange(int unit) {
      var local = scratch.get();
      local.deadline = System.nanoTime() + UNIT_NS;
      int first = unit * nChunks / nUnits;
      int end = (unit + 1) * nChunks / nUnits;
      for (int index = first; index < end && !cancel; index++) {
         if (System.nanoTime() > local.deadline) {
            slowUnits.increment();
            return;
         }
         try {
            plans[index].build(IN, local);
         } catch (Throwable failure) {
            buildFails.increment();
            if (buildFails.sum() == 1) PZOLogger.warn("[DrawPlan] Chunk plan failed: " + failure);
         }
         attempts.increment();
      }
   }

   public static void finish() {
      Reader.stop();
      join();
      TileReplay.commitPending();
      ready = false;
      releasePlans();
   }

   private static void join() {
      if (flying) {
         flying = false;
         long var0 = System.nanoTime();
         cancel = true;
         if (buildJob.join() != null) errors.increment();
         buildJob = null;
         long var3 = System.nanoTime() - var0;
         joinNs += var3;
         if (var3 > joinMaxNs) {
            joinMaxNs = var3;
         }

         if (!stopped) {
            windowNs = windowNs + (var0 - forkAt);
         }

         int var5 = nChunks;
         int var6 = 0;
         long var7 = 0L;

         for (int var9 = 0; var9 < var5; var9++) {
            Plan var10 = plans[var9];
            if (var10.done) {
               var6++;
               var7 += var10.buildNs;
            }
         }

         chunksPlanned += var6;
         chunksNotDone += var5 - var6;
         workerNs += var7;
         if (var6 == var5) {
            estWorkNs = (estWorkNs * 3L + var7) / 4L;
         }

         netLossStep(var7 - passForkNs - var3);
         boolean var13 = longRun();
         boolean var14 = var6 * 2 < var5;
         if (var3 > LONG_WAIT_NS) {
            longWaits++;
            if (BACKOFF) {
               backoff += 120;
               if (var13) {
                  earlyBackoff += 120;
               }
               recordBackoff("plan join", passForkNs, var3);
            }
         } else if (BACKOFF && passForkNs + var3 > LONG_WAIT_NS) {
            backoff = Math.max(backoff, STAND_BACK);
            slowSetupBackoffs++;
            recordBackoff("plan setup", passForkNs, var3);
         }

         int var11 = var13 ? LOW_RUN : LOW_EARLY;
         if (var14) {
            lowPasses++;
            if (++lowStreak >= var11) {
               if (BACKOFF) {
                  backoff += STAND_BACK;
               }

               lowStreak = var11 - REARM;
               lowBackoffs++;
            }
         } else {
            lowStreak = 0;
         }

         if (var13) {
            if (spared) {
               sparedChunks += var6;
            } else if (var14) {
               if (++earlyStreak >= LOW_EARLY) {
                  if (BACKOFF) {
                     earlyBackoff += STAND_BACK;
                  }

                  earlyStreak = LOW_EARLY - REARM;
               }
            } else {
               earlyStreak = 0;
            }
         }
      }
   }

   private static void recordBackoff(String reason, long fork, long join) {
      var event = new Standdown();
      if (event.isEnabled()) {
         event.reason = reason;
         event.forkUs = fork / 1000;
         event.joinUs = join / 1000;
         event.commit();
      }
   }

   private static void recordStats() {
      var event = new Stats();
      if (event.isEnabled()) {
         event.passes = passes;
         event.forks = forks;
         event.chunkHandoffSkips = skipChunkHandoff;
         event.buildFails = buildFails.sum();
         event.plannedLevels = levelsPlan;
         event.depthPairs = Depth.skipped;
         event.waterAnswers = Water.answered;
         event.peakForkUs = forkMaxNs / 1000;
         event.peakJoinUs = joinMaxNs / 1000;
         event.slowSetupBackoffs = slowSetupBackoffs;
         event.commit();
      }
   }

   @Name("pzo.DrawPlanStats")
   @Label("PZO DrawPlan Stats")
   @StackTrace(false)
   private static final class Stats extends Event {
      long passes, forks, chunkHandoffSkips, buildFails, plannedLevels, depthPairs, waterAnswers;
      long peakForkUs, peakJoinUs, slowSetupBackoffs;
   }

   @Name("pzo.DrawPlanStanddown")
   @Label("PZO DrawPlan Standdown")
   @StackTrace(false)
   private static final class Standdown extends Event {
      String reason;
      long forkUs;
      long joinUs;
   }

   private static void netLossStep(long var0) {
      if (NETLOSS) {
         nlGainNs += var0;
         if (++nlPasses >= NETLOSS_WINDOW) {
            netLossWindows++;
            netLossLastUs = nlGainNs / 1000L / nlPasses;
            boolean var2 = netLoss(nlGainNs, nlPasses, NETLOSS_MARGIN_NS);
            nlPasses = 0;
            nlGainNs = 0L;
            if (var2 && BACKOFF) {
               backoff = backoff + NETLOSS_BACK;
               netLossBackoffs++;
               PZOLogger.info("[DrawPlan] Paused for " + NETLOSS_BACK + " passes after averaging "
                   + netLossLastUs + " us net benefit");
            }
         }
      }
   }

   static boolean longRun() {
      return true;
   }

   private static void releasePlans() {
      if (!released) {
         released = true;
         int var0 = Math.min(nChunks, plans.length);

         for (int var1 = 0; var1 < var0; var1++) {
            plans[var1].release();
         }

         nChunks = 0;
      }
   }

   private static void fail(Throwable var0) {
      errors.increment();
      ready = false;
      if (++errorCount == 1) {
         PZOLogger.info("DrawPlan helper failed, stock draw used: " + var0);
      }

      if (errorCount >= 8 && on) {
         on = false;
         PZOLogger.info("DrawPlan switched off after " + errorCount + " failures (stock draw from now on)");
      }
   }

   private static Plan find(Object var0) {
      int var1 = nChunks;
      Plan[] var2 = plans;
      int var3 = cursor;
      if (var3 >= var1) {
         var3 = 0;
      }

      for (int var4 = 0; var4 < var1; var4++) {
         int var5 = var3 + var4;
         if (var5 >= var1) {
            var5 -= var1;
         }

         if (var2[var5].chunk == var0) {
            cursor = var5 + 1;
            return var2[var5];
         }
      }

      return null;
   }

   public static void level(Object var0, int cell, Object player, int chunk) {
      if (on) {
         if (chunk < seenLo) {
            seenLo = chunk;
         }

         if (chunk > seenHi) {
            seenHi = chunk;
         }

         if (ready && cell == IN.player) {
            if (!stopped) {
               stopped = true;
               cancel = true;
               windowNs = windowNs + (System.nanoTime() - forkAt);
               Reader.passStarts();
            }

            Plan z = null;
            int plan = 0;
            int kind = 0;

            try {
               z = find(player);
               if (z != null && z.done) {
                  kind = chunk - z.zLo;
                  if (kind >= 0 && kind < z.nLev) {
                     plan = check(z, kind);
                  }
               }
            } catch (Throwable var8) {
               fail(var8);
               plan = 0;
            }

            if (plan == 1) {
               levelsOff++;
               return;
            }

            if (plan == 2) {
               levelsEmpty++;
               return;
            }

            if (plan == 3) {
               levelsPlan++;
               Depth.flush();
               draw(var0, cell, player, z, kind, chunk);
               return;
            }

            levelsStock++;
         }
      }

      Depth.flush();
      stock(var0, cell, player, chunk);
   }

   private static int check(Plan var0, int plan) {
      byte level = var0.kind[plan];
      if (level != 0 && level != 1) {
         if (((List)var0.listC[plan]).size() == var0.szC[plan]
            && ((List)var0.listI[plan]).size() == var0.szI[plan]
            && ((List)var0.listT[plan]).size() == var0.szT[plan]) {
            return level;
         }

         levelsStale++;
         return 0;
      } else {
         return level;
      }
   }

   private static void stock(Object var0, int cell, Object player, int chunk) {
      try {
         Hook.S.STOCK_LEVEL.invokeExact((Object)var0, (int)cell, (Object)player, (int)chunk);
      } catch (Throwable failure) {
         throw (RuntimeException)sneaky(failure);
      }
   }

   private static void draw(Object var0, int cell, Object player, Plan chunk, int plan, int level) {
      int z = -1;
      int end = 0;
      int from = -1;
      step = 4;
      drew = false;
      inGame = false;

      try {
         z = chunk.sqTo[plan];
         end = chunk.sqFrom[plan];
         from = end;
         boolean index = IN.water;
         boolean plannedWater = Water.usable(index);
         Object[] waterUsable = chunk.objs;
         boolean[] objects = chunk.tree;
         Object trees = Hook.B.L_TRANS;
         Object translucent = Hook.B.L_TRANS_SE;

         while (from < z) {
            step = 0;
            drew = false;
            Object southeast = chunk.sq[from];
            int square = chunk.sqObj[from];
            int first = chunk.sqT[from];
            int countTranslucent = chunk.sqSE[from];
            int countSoutheast = chunk.sqO[from];
            int countOutline = square + first + countTranslucent + countSoutheast;
            boolean afterOutline = ((List)(Object)Hook.B.SQ_OBJECTS.invokeExact((Object)southeast)).size() == chunk.sqN[from];

            for (int unchanged = square; afterOutline && unchanged < countOutline; unchanged++) {
               afterOutline = (Object)Hook.B.OBJ_SQUARE.invokeExact((Object)waterUsable[unchanged]) == southeast;
            }

            if (!afterOutline) {
               squaresStock++;
               Water.cur = null;
               stockSteps(var0, player, southeast, 0);
            } else {
               squaresPlan++;
               if (chunk.sqDry[from] && plannedWater) {
                  Water.cur = southeast;
                  Water.sqDry++;
               } else {
                  Water.cur = null;
                  if (index) {
                     if (chunk.sqDry[from]) {
                        Water.sqStale++;
                     } else {
                        Water.sqOther++;
                     }
                  }
               }


               boolean failure = false;
               boolean canSplice = TileParallel.canSpliceSquare(chunk, southeast);
               int checkObject = square + first + countTranslucent;

               for (int fromOutline = square; fromOutline < square + first; fromOutline++) {
                  Object tile = waterUsable[fromOutline];
                  Object[] object = (Object[])Hook.B.OBJ_INFO.invokeExact((Object)tile);
                  Object renderInfo = object[cell];
                  if (renderInfo != null && (Object)Hook.B.INFO_LAYER.invokeExact((Object)renderInfo) == trees) {
                     if (!objects[fromOutline]) {
                        flushTrees();
                     }

                     objectsDrawn++;
                     drew = true;
                     inGame = true;
                     if (canSplice && !objects[fromOutline] && chunk.objBufCount != null && chunk.objBufCount[fromOutline] > 0) {
                        int spliced = TileParallel.trySpliceRun(chunk, fromOutline, square + first, trees, cell);
                        if (spliced > 0) {
                           objectsDrawn += spliced - 1;
                           inGame = false;
                           fromOutline += spliced - 1;
                           continue;
                        }
                     }
                     TileReplay.drawOrRecord(var0, tile, southeast, renderInfo);
                     inGame = false;
                     if (!failure && (boolean)Hook.B.INFO_OUTLINE.invokeExact((Object)renderInfo)) {
                        failure = !planned(waterUsable, checkObject, countOutline, tile);
                     }
                  } else {
                     objectsLeft++;
                  }
               }

               step = 1;
               drew = false;
               if (itemsNow(southeast)) {
                  items(var0, player, southeast);
               }

               step = 2;
               drew = false;

               for (int outlineChanged = square + first; outlineChanged < checkObject; outlineChanged++) {
                  Object otherObject = waterUsable[outlineChanged];
                  Object[] otherInfo = (Object[])Hook.B.OBJ_INFO.invokeExact((Object)otherObject);
                  Object otherRenderInfo = otherInfo[cell];
                  if (otherRenderInfo != null && (Object)Hook.B.INFO_LAYER.invokeExact((Object)otherRenderInfo) == translucent) {
                     if (!objects[outlineChanged]) {
                        flushTrees();
                     }

                     objectsDrawn++;
                     drew = true;
                     inGame = true;
                     if (canSplice && !objects[outlineChanged] && chunk.objBufCount != null && chunk.objBufCount[outlineChanged] > 0) {
                        int spliced = TileParallel.trySpliceRun(chunk, outlineChanged, checkObject, translucent, cell);
                        if (spliced > 0) {
                           objectsDrawn += spliced - 1;
                           inGame = false;
                           outlineChanged += spliced - 1;
                           continue;
                        }
                     }
                     TileReplay.drawOrRecord(var0, otherObject, southeast, otherRenderInfo);
                     inGame = false;
                     if (!failure && (boolean)Hook.B.INFO_OUTLINE.invokeExact((Object)otherRenderInfo)) {
                        failure = !planned(waterUsable, checkObject, countOutline, otherObject);
                     }
                  } else {
                     objectsLeft++;
                  }
               }

               step = 3;
               drew = false;
               Hook.B.CELL_SET_FRAME_OUTLINE.invokeExact((Object)var0, (boolean)true);
               if (failure) {
                  outlineStock++;
                  drew = true;
                  inGame = true;
                  Hook.B.CELL_OUTLINE.invokeExact((Object)var0, (Object)southeast, (boolean)false);
                  inGame = false;
               } else {
                  for (int otherTile = checkObject; otherTile < countOutline; otherTile++) {
                     Object ignored = waterUsable[otherTile];
                     Object[] ignored2 = (Object[])Hook.B.OBJ_INFO.invokeExact((Object)ignored);
                     Object otherPlayerInfo = ignored2[cell];
                     if (otherPlayerInfo != null && (boolean)Hook.B.INFO_OUTLINE.invokeExact((Object)otherPlayerInfo)) {
                        objectsDrawn++;
                        drew = true;
                        inGame = true;
                        Hook.B.CELL_OBJECT.invokeExact((Object)var0, (Object)ignored);
                        inGame = false;
                     } else {
                        objectsLeft++;
                     }
                  }
               }

               Hook.B.CELL_SET_FRAME_OUTLINE.invokeExact((Object)var0, (boolean)false);
               step = 4;
            }

            from++;
         }

         Water.cur = null;
         drawThrows = 0;
      } catch (Throwable playerInfo) {
         Water.cur = null;
         if (inGame) {
            inGame = false;
            if (++drawThrows >= 3 && on) {
               on = false;
               PZOLogger.info("DrawPlan switched off: an exception left the plan draw 3 times in a row (" + playerInfo + "); stock draw from now on");
            }

            errors.increment();
            throw (RuntimeException)sneaky(playerInfo);
         }

         handOverSquare = from - end;
         handOverStep = step;
         ownFailure(playerInfo);
         if (from < 0) {
            stock(var0, cell, player, level);
         } else {
            handOver(var0, player, chunk, from, z);
         }
      }
   }

   private static void ownFailure(Throwable var0) {
      errors.increment();
      ready = false;
      if (on) {
         on = false;
         PZOLogger.info("DrawPlan switched off: the plan draw failed (" + var0 + "); the rest of this level and every later one is drawn by the stock code");
      }
   }

   private static void handOver(Object var0, Object var1, Plan var2, int var3, int var4) {
      try {
         if (var3 < var4) {
            int var5 = drew ? step + 1 : step;
            if (step == 3 && drew) {
               setOutlineFrame(var0, false);
            }

            if (var5 <= 3) {
               stockSteps(var0, var1, var2.sq[var3], var5);
            }

            for (int var6 = var3 + 1; var6 < var4; var6++) {
               stockSteps(var0, var1, var2.sq[var6], 0);
            }
         }
      } catch (Throwable var8) {
         if (inGame) {
            inGame = false;
            throw (RuntimeException)sneaky(var8);
         }

         errors.increment();
         PZOLogger.info("DrawPlan: the stock hand-over failed too (" + var8 + "); the rest of this level is missing from this frame");
         if (step == 3) {
            try {
               setOutlineFrame(var0, false);
            } catch (Throwable var7) {
               errors.increment();
            }
         }
      }
   }

   private static void setOutlineFrame(Object var0, boolean var1) throws Throwable {
      Hook.B.CELL_SET_FRAME_OUTLINE.invokeExact((Object)var0, (boolean)var1);
   }

   private static boolean planned(Object[] var0, int var1, int var2, Object var3) {
      for (int var4 = var1; var4 < var2; var4++) {
         if (var0[var4] == var3) {
            return true;
         }
      }

      return false;
   }

   private static void flushTrees() throws Throwable {
      Object var0 = (Object)Hook.B.TREES_CURRENT.invokeExact();
      if (!((ArrayList)(Object)Hook.B.TREES_LIST.invokeExact((Object)var0)).isEmpty()) {
         drew = true;
         inGame = true;
         Object queued = (Object)Hook.B.SPR_GENERIC.invokeExact((Object)(Object)Hook.B.SPR_INSTANCE.invokeExact(), (Object)var0);
         Object var1 = (Object)Hook.B.TREES_ALLOC.invokeExact();
         inGame = false;
         Hook.B.TREES_SET_CURRENT.invokeExact((Object)var1);
         inGame = true;
         Hook.B.TREES_INIT.invokeExact((Object)(Object)Hook.B.TREES_CURRENT.invokeExact());
         inGame = false;
      }
   }

   private static boolean itemsNow(Object var0) throws Throwable {
      if (((ArrayList)(Object)Hook.B.SQ_WORLD.invokeExact((Object)var0)).isEmpty()) {
         return false;
      }

      Object var1 = (Object)Hook.B.DEBUG_FBO.invokeExact((Object)(Object)Hook.B.DEBUG_INSTANCE.invokeExact());
      return (boolean)Hook.B.OPT_GET.invokeExact((Object)(Object)Hook.B.DFBO_ITEMS.invokeExact((Object)var1));
   }

   private static void items(Object var0, Object var1, Object var2) throws Throwable {
      Object var3 = var2;
      if ((Object)Hook.B.SQ_CHUNK.invokeExact((Object)var2) != var1) {
         int var4 = (int)Hook.B.SQ_Z.invokeExact((Object)var2);
         inGame = true;
         var3 = (Object)Hook.B.CHUNK_SQUARE.invokeExact((Object)var1, (int)0, (int)0, (int)var4);
         inGame = false;
      }

      drew = true;
      inGame = true;
      Hook.B.CELL_ITEMS.invokeExact((Object)var0, (Object)var2, (Object)var3, (boolean)false);
      inGame = false;
   }

   private static void stockSteps(Object var0, Object var1, Object var2, int var3) throws Throwable {
      if (var3 <= 0) {
         step = 0;
         drew = true;
         inGame = true;
         Hook.B.CELL_SQUARE.invokeExact((Object)var0, (Object)var2);
         inGame = false;
      }

      if (var3 <= 1) {
         step = 1;
         drew = false;
         if (itemsNow(var2)) {
            items(var0, var1, var2);
         }
      }

      if (var3 <= 2) {
         step = 2;
         drew = true;
         inGame = true;
         Hook.B.CELL_SQUARE_SE.invokeExact((Object)var0, (Object)var2);
         inGame = false;
      }

      if (var3 <= 3) {
         step = 3;
         drew = false;
         Hook.B.CELL_SET_FRAME_OUTLINE.invokeExact((Object)var0, (boolean)true);
         drew = true;
         inGame = true;
         Hook.B.CELL_OUTLINE.invokeExact((Object)var0, (Object)var2, (boolean)false);
         inGame = false;
         Hook.B.CELL_SET_FRAME_OUTLINE.invokeExact((Object)var0, (boolean)false);
      }

      step = 4;
   }

   static final class B {
      static final MethodHandle CELL_PPD;
      static final MethodHandle PPD_CHUNKS;
      static final MethodHandle CELL_OBJECT;
      static final MethodHandle CELL_SQUARE;
      static final MethodHandle CELL_SQUARE_SE;
      static final MethodHandle CELL_OUTLINE;
      static final MethodHandle CELL_ITEMS;
      static final MethodHandle CELL_SET_FRAME_OUTLINE;
      static final MethodHandle CHUNK_LEVELS;
      static final MethodHandle CHUNK_CUTS;
      static final MethodHandle CHUNK_WX;
      static final MethodHandle CHUNK_WY;
      static final MethodHandle CHUNK_SQUARE;
      static final MethodHandle LV_ONSCREEN;
      static final MethodHandle LV_ITEMS;
      static final MethodHandle LV_FRAMES;
      static final MethodHandle LV_TRANS;
      static final MethodHandle CUTS_MAP;
      static final MethodHandle MAP_GET;
      static final MethodHandle LD_FLAGS;
      static final MethodHandle LD_LEVEL;
      static final MethodHandle LD_OWNER;
      static final MethodHandle SQ_X;
      static final MethodHandle SQ_Y;
      static final MethodHandle SQ_Z;
      static final MethodHandle SQ_CHUNK;
      static final MethodHandle SQ_OBJECTS;
      static final MethodHandle SQ_WORLD;
      static final MethodHandle SQ_HAS_TREE;
      static final MethodHandle OBJ_INFO;
      static final MethodHandle OBJ_SQUARE;
      static final MethodHandle INFO_LAYER;
      static final MethodHandle INFO_OUTLINE;
      static final MethodHandle TREES_CURRENT;
      static final MethodHandle TREES_SET_CURRENT;
      static final MethodHandle TREES_LIST;
      static final MethodHandle TREES_ALLOC;
      static final MethodHandle TREES_INIT;
      static final MethodHandle SPR_INSTANCE;
      static final MethodHandle SPR_GENERIC;
      static final MethodHandle CAM_FS;
      static final MethodHandle FS_OFFX;
      static final MethodHandle FS_OFFY;
      static final MethodHandle FS_WIDTH;
      static final MethodHandle FS_HEIGHT;
      static final MethodHandle UTILS_X;
      static final MethodHandle UTILS_Y;
      static final MethodHandle WORLD_INSTANCE;
      static final MethodHandle WORLD_META;
      static final MethodHandle META_MAXX;
      static final MethodHandle DEBUG_INSTANCE;
      static final MethodHandle DEBUG_FBO;
      static final MethodHandle DFBO_ITEMS;
      static final MethodHandle OPT_GET;
      static final Class<?> LD_CLASS;
      static final Class<?> TREE_CLASS;
      static final Object L_TRANS;
      static final Object L_TRANS_SE;

      static {
         try {
            Patcher.Names var0 = Hook.names;
            String var1 = var0.cell;
            String var2 = var0.get("chunk.class");
            String var3 = var0.get("levels.class");
            String var4 = var0.get("square.class");
            String var5 = var0.get("ld.class");
            String var6 = var0.get("object.class");
            String var7 = var0.get("info.class");
            String var8 = var0.get("trees.class");
            String var9 = var0.get("fs.class");
            CELL_PPD = Hook.getter(var1, var0.get("cell.perPlayer"), Object[].class);
            PPD_CHUNKS = Hook.getter(var0.get("ppd.class"), var0.get("ppd.chunks"), Object.class);
            CELL_OBJECT = Hook.virt(var1, var0.get("cell.object"), var0.get("cell.object.desc"));
            CELL_SQUARE = Hook.priv(var1, var0.get("cell.square"), var0.get("cell.square.desc"));
            CELL_SQUARE_SE = Hook.priv(var1, var0.get("cell.squareSE"), var0.get("cell.squareSE.desc"));
            CELL_OUTLINE = Hook.priv(var1, var0.get("cell.outline"), var0.get("cell.outline.desc"));
            CELL_ITEMS = Hook.priv(var1, var0.get("cell.items"), var0.get("cell.items.desc"));
            CELL_SET_FRAME_OUTLINE = Hook.setter(var1, var0.get("cell.frameOutline"), boolean.class);
            CHUNK_LEVELS = Hook.getter(var2, var0.get("chunk.levels"), Object[].class);
            CHUNK_CUTS = Hook.getter(var2, var0.get("chunk.cuts"), Object.class);
            CHUNK_WX = Hook.getter(var2, var0.get("chunk.wx"), int.class);
            CHUNK_WY = Hook.getter(var2, var0.get("chunk.wy"), int.class);
            CHUNK_SQUARE = Hook.virt(var2, var0.get("chunk.square"), var0.get("chunk.square.desc"));
            LV_ONSCREEN = Hook.virt(var3, var0.get("levels.onScreen"), var0.get("levels.onScreen.desc"));
            LV_ITEMS = Hook.virt(var3, var0.get("levels.items"), var0.get("levels.list.desc"));
            LV_FRAMES = Hook.virt(var3, var0.get("levels.frames"), var0.get("levels.list.desc"));
            LV_TRANS = Hook.virt(var3, var0.get("levels.trans"), var0.get("levels.list.desc"));
            CUTS_MAP = Hook.getter(var0.get("cuts.class"), var0.get("cuts.map"), Object.class);
            MAP_GET = Hook.virt(var0.get("map.class"), var0.get("map.get"), var0.get("map.get.desc"));
            LD_CLASS = Hook.cls(var5);
            LD_FLAGS = Hook.getter(var5, var0.get("ld.flags"), byte[][].class);
            LD_LEVEL = Hook.getter(var5, var0.get("ld.level"), int.class);
            LD_OWNER = Hook.getter(var5, var0.get("ld.owner"), Object.class);
            SQ_X = Hook.getter(var4, var0.get("square.x"), int.class);
            SQ_Y = Hook.getter(var4, var0.get("square.y"), int.class);
            SQ_Z = Hook.getter(var4, var0.get("square.z"), int.class);
            SQ_CHUNK = Hook.getter(var4, var0.get("square.chunk"), Object.class);
            SQ_OBJECTS = Hook.getter(var4, var0.get("square.objects"), Object.class);
            SQ_WORLD = Hook.getter(var4, var0.get("square.worldObjects"), Object.class);
            SQ_HAS_TREE = Hook.getter(var4, var0.get("square.hasTree"), boolean.class);
            OBJ_INFO = Hook.getter(var6, var0.get("object.info"), Object[].class);
            OBJ_SQUARE = Hook.getter(var6, var0.get("object.square"), Object.class);
            INFO_LAYER = Hook.getter(var7, var0.get("info.layer"), Object.class);
            INFO_OUTLINE = Hook.getter(var7, var0.get("info.outline"), boolean.class);
            Class var10 = Hook.cls(var0.get("layer.class"));
            L_TRANS = var10.getField(var0.get("layer.trans")).get(null);
            L_TRANS_SE = var10.getField(var0.get("layer.transSE")).get(null);
            TREE_CLASS = Hook.cls(var0.get("tree.class"));
            TREES_CURRENT = Hook.staticGetter(var8, var0.get("trees.current"), Object.class);
            TREES_SET_CURRENT = Hook.staticSetter(var8, var0.get("trees.current"), Object.class);
            TREES_LIST = Hook.getter(var8, var0.get("trees.list"), Object.class);
            TREES_ALLOC = Hook.stat(var8, var0.get("trees.alloc"), var0.get("trees.alloc.desc"));
            TREES_INIT = Hook.virt(var8, var0.get("trees.init"), var0.get("trees.init.desc"));
            SPR_INSTANCE = Hook.staticGetter(var0.get("sprites.class"), var0.get("sprites.instance"), Object.class);
            SPR_GENERIC = Hook.virt(var0.get("sprites.class"), var0.get("sprites.generic"), var0.get("sprites.generic.desc"));
            CAM_FS = Hook.staticGetter(var0.get("camera.class"), var0.get("camera.frameState"), Object.class);
            FS_OFFX = Hook.getter(var9, var0.get("fs.offX"), float.class);
            FS_OFFY = Hook.getter(var9, var0.get("fs.offY"), float.class);
            FS_WIDTH = Hook.getter(var9, var0.get("fs.width"), int.class);
            FS_HEIGHT = Hook.getter(var9, var0.get("fs.height"), int.class);
            UTILS_X = Hook.stat(var0.get("utils.class"), var0.get("utils.x"), var0.get("utils.desc"));
            UTILS_Y = Hook.stat(var0.get("utils.class"), var0.get("utils.y"), var0.get("utils.desc"));
            WORLD_INSTANCE = Hook.staticGetter(var0.get("world.class"), var0.get("world.instance"), Object.class);
            WORLD_META = Hook.virt(var0.get("world.class"), var0.get("world.meta"), var0.get("world.meta.desc"));
            META_MAXX = Hook.virt(var0.get("meta.class"), var0.get("meta.maxX"), var0.get("meta.maxX.desc"));
            DEBUG_INSTANCE = Hook.staticGetter(var0.get("debug.class"), var0.get("debug.instance"), Object.class);
            DEBUG_FBO = Hook.getter(var0.get("debug.class"), var0.get("debug.fbo"), Object.class);
            DFBO_ITEMS = Hook.getter(var0.get("dfbo.class"), var0.get("dfbo.items"), Object.class);
            OPT_GET = Hook.virt(var0.get("opt.class"), var0.get("opt.get"), var0.get("opt.get.desc"));
         } catch (Throwable var11) {
            throw new ExceptionInInitializerError(var11);
         }
      }
   }

   static final class In {
      int player;
      int zLo;
      int zHi;
      int worldRight;
      int width;
      int height;
      float offX;
      float offY;
      boolean water;
   }

   static final class S {
      static final MethodHandle STOCK_LEVEL;

      static {
         try {
            Patcher.Names var0 = Hook.names;
            STOCK_LEVEL = Hook.priv(var0.cell, var0.get("cell.level"), var0.get("cell.level.desc"));
         } catch (Throwable var1) {
            throw new ExceptionInInitializerError(var1);
         }
      }
   }
}
