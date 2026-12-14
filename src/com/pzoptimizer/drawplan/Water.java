package com.pzoptimizer.drawplan;

import com.pzoptimizer.PZOLogger;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassVisitor;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Handle;
import com.pzoptimizer.shaded.asm.Label;
import com.pzoptimizer.shaded.asm.MethodVisitor;

public final class Water {
   static final String WATER = "com/pzoptimizer/drawplan/Water";
   static final boolean ITEM = !"off".equalsIgnoreCase(System.getProperty("pzo.drawPlan.water", ""));
   static volatile boolean spriteEdited;
   static volatile boolean squareEdited;
   static volatile boolean on = true;
   static volatile int epoch;
   static Thread quietBy;
   private static final VarHandle EPOCH;
   static int snapEpoch;
   static int bind;
   static int countdown;
   static Object cur;
   static boolean told;
   static volatile String skipped;
   public static long sqDry;
   public static long sqOther;
   public static long sqStale;
   public static long answered;
   public static long stale;
   public static long checks;
   public static long mismatches;

   static {
      try {
         EPOCH = MethodHandles.lookup().findStaticVarHandle(Water.class, "epoch", int.class);
      } catch (ReflectiveOperationException var1) {
         throw new ExceptionInInitializerError(var1);
      }

   }

   private Water() {
   }

   public static void cleared(Object var0) {
      Thread var1 = quietBy;
      if (var1 != null && var1 == Thread.currentThread()) {
         quietBy = null;
      } else {
         if (var0 != null) {
            EPOCH.getAndAdd((int)1);
         }
      }
   }

   public static void quiet() {
      quietBy = Thread.currentThread();
   }

   public static void created(Object var0) {
      if (var0 != null) {
         EPOCH.getAndAdd((int)1);
      }
   }

   public static boolean dry(Object var0) {
      if (var0 != cur || var0 == null) {
         return false;
      } else if (epoch != snapEpoch) {
         stale++;
         cur = null;
         return false;
      } else {
         answered++;
         return true;
      }
   }

   static boolean active() {
      return ITEM && on && spriteEdited && squareEdited;
   }

   static boolean fork() {
      cur = null;
      if (!told && ITEM) {
         told = true;
         if (!spriteEdited || !squareEdited) {
            PZOLogger.info(
               "SKIPPED DrawPlan water: "
                  + (skipped != null ? skipped : (!spriteEdited ? "the sprite class" : "the square class") + " was not edited")
                  + "; every lookup runs as stock"
            );
         }
      }

      if (active() && bound()) {
         snapEpoch = epoch;
         return true;
      } else {
         return false;
      }
   }

   static boolean plannedDry(Object var0) throws Throwable {
      Object var1 = (Object)Water.B.FIELD.invokeExact((Object)var0);
      if (var1 == null) {
         return false;
      } else {
         return !(boolean)Water.B.HAS.invokeExact((Object)var1) && !(boolean)Water.B.SHORE.invokeExact((Object)var1);
      }
   }

   static boolean usable(boolean var0) {
      return var0 && on && epoch == snapEpoch;
   }

   private static boolean bound() {
      if (bind == 0) {
         try {
            if (Water.B.FIELD == null || Water.B.GET == null) {
               throw new IllegalStateException("no handles");
            }

            bind = 1;
            PZOLogger.info("APPLIED DrawPlan water: planned answers bound (the sprite draw's water lookup is answered by the plan)");
         } catch (Throwable var2) {
            bind = -1;
            on = false;
            Throwable var1 = var2.getCause() == null ? var2 : var2.getCause();
            PZOLogger.info("SKIPPED DrawPlan water: the plan side could not bind (" + var1 + "); every lookup runs as stock");
         }
      }

      return bind == 1;
   }

   public static byte[] editSprite(byte[] var0, Patcher.Names var1, int[] var2) {
      ClassReader var3 = new ClassReader(var0);
      String var4 = var1.get("water.sprite.class");
      final String var5 = var1.get("water.prep");
      final String var6 = var1.get("water.prep.desc");
      final String var7 = var1.get("square.class");
      final String var8 = var1.get("water.get");
      final String var9 = var1.get("water.get.desc");
      final String var10 = var1.get("object.class");
      final String var11 = var1.get("object.square");
      if (!var3.getClassName().equals(var4)) {
         throw new IllegalStateException("class is " + var3.getClassName() + ", expected " + var4);
      } else {
         ClassWriter var12 = new ClassWriter(1);
         final int[] var13 = new int[4];
         var3.accept(new ClassVisitor(589824, var12) {
            public MethodVisitor visitMethod(int var1, String var2x, String var3x, String var4x, String[] var5x) {
               MethodVisitor var6x = super.visitMethod(var1, var2x, var3x, var4x, var5x);
               final boolean var7x = var2x.equals(var5) && var3x.equals(var6);
               if (var7x) {
                  var13[1]++;
               }

               return new Water.Buffered(var6x) {
                  @Override
                  boolean isLookup(int var1, String var2x, String var3x, String var4x) {
                     if (var2x.equals("com/pzoptimizer/drawplan/Water")) {
                        var13[0]++;
                     }

                     boolean var5xx = var2x.equals(var7) && var3x.equals(var8) && var4x.equals(var9);
                     if (var5xx && var7x) {
                        var13[2]++;
                     }

                     return var7x && var13[3] == 0 && var5xx && var1 == 182;
                  }

                  @Override
                  boolean isSquare(int var1, String var2x, String var3x) {
                     return var7x && var13[3] == 0 && var1 == 180 && var2x.equals(var10) && var3x.equals(var11);
                  }

                  @Override
                  void edit(Label var1) {
                     var13[3]++;
                     this.out.visitVarInsn(25, this.var);
                     this.out.visitFieldInsn(180, this.fOwner, this.fName, this.fDesc);
                     this.out.visitMethodInsn(184, "com/pzoptimizer/drawplan/Water", "dry", "(Ljava/lang/Object;)Z", false);
                     this.out.visitJumpInsn(154, var1);
                  }
               };
            }
         }, 0);
         if (var13[0] != 0) {
            throw new Patcher.Already(var4 + " already calls com/pzoptimizer/drawplan/Water");
         } else if (var13[1] != 1) {
            throw new IllegalStateException("expected 1 " + var5 + var6 + " method, found " + var13[1]);
         } else if (var13[2] == 2 && var13[3] == 1) {
            var2[0] = var13[3];
            return var12.toByteArray();
         } else {
            throw new IllegalStateException("expected 2 water lookups with 1 null test in " + var5 + ", found " + var13[2] + " / " + var13[3]);
         }
      }
   }

   public static byte[] editSquare(byte[] var0, Patcher.Names var1, int[] var2) {
      ClassReader var3 = new ClassReader(var0);
      final String var4 = var1.get("square.class");
      final String var5 = var1.get("water.get");
      final String var6 = var1.get("water.get.desc");
      final String var7 = var1.get("water.clear");
      final String var8 = var1.get("water.clear.desc");
      final String var9 = var1.get("water.geo.class");
      final String var10 = var1.get("water.geo.init");
      final String var11 = var1.get("water.geo.init.desc");
      final String var12 = var1.get("water.field");
      if (!var3.getClassName().equals(var4)) {
         throw new IllegalStateException("class is " + var3.getClassName() + ", expected " + var4);
      }

      ClassWriter var13 = new ClassWriter(1);
      final int[] var14 = new int[6];
      var3.accept(new ClassVisitor(589824, var13) {
         public MethodVisitor visitMethod(int var1, String var2x, String var3x, String var4x, String[] var5x) {
            MethodVisitor var6x = super.visitMethod(var1, var2x, var3x, var4x, var5x);
            final boolean var7x = var2x.equals(var7) && var3x.equals(var8);
            final boolean var8x = var2x.equals(var5) && var3x.equals(var6);
            if (var7x) {
               var14[1]++;
            }

            if (var8x) {
               var14[2]++;
            }

            return new MethodVisitor(589824, var6x) {
               public void visitCode() {
                  super.visitCode();
                  if (var7x) {
                     var14[3]++;
                     super.visitVarInsn(25, 0);
                     super.visitFieldInsn(180, var4, var12, "L" + var9 + ";");
                     super.visitMethodInsn(184, "com/pzoptimizer/drawplan/Water", "cleared", "(Ljava/lang/Object;)V", false);
                  }
               }

               public void visitMethodInsn(int var1, String var2x, String var3x, String var4xx, boolean var5xx) {
                  if (var2x.equals("com/pzoptimizer/drawplan/Water")) {
                     var14[0]++;
                  }

                  boolean var6xx = var8x && var2x.equals(var4) && var3x.equals(var7) && var4xx.equals(var8);
                  if (var6xx) {
                     var14[5]++;
                     super.visitMethodInsn(184, "com/pzoptimizer/drawplan/Water", "quiet", "()V", false);
                  }

                  super.visitMethodInsn(var1, var2x, var3x, var4xx, var5xx);
                  if (var8x && var2x.equals(var9) && var3x.equals(var10) && var4xx.equals(var11)) {
                     var14[4]++;
                     super.visitInsn(89);
                     super.visitMethodInsn(184, "com/pzoptimizer/drawplan/Water", "created", "(Ljava/lang/Object;)V", false);
                  }
               }
            };
         }
      }, 0);
      if (var14[0] != 0) {
         throw new Patcher.Already(var4 + " already calls com/pzoptimizer/drawplan/Water");
      }

      if (var14[1] != 1 || var14[2] != 1) {
         throw new IllegalStateException("expected 1 " + var7 + " and 1 " + var5 + " method, found " + var14[1] + " / " + var14[2]);
      }

      if (var14[3] == 1 && var14[4] == 1 && var14[5] >= 1) {
         var2[0] = var14[3];
         var2[1] = var14[4];
         if (var2.length > 2) {
            var2[2] = var14[5];
         }

         return var13.toByteArray();
      } else {
         throw new IllegalStateException("expected 1 clear entry, 1 creation site and own clear calls, found " + var14[3] + " / " + var14[4] + " / " + var14[5]);
      }
   }

   static final class B {
      static final MethodHandle FIELD;
      static final MethodHandle HAS;
      static final MethodHandle SHORE;
      static final MethodHandle GET;
      static final MethodHandle VALID;

      static {
         try {
            Patcher.Names var0 = Hook.names;
            String var1 = var0.get("square.class");
            String var2 = var0.get("water.geo.class");
            FIELD = Hook.getter(var1, var0.get("water.field"), Object.class);
            HAS = Hook.getter(var2, var0.get("water.geo.has"), boolean.class);
            SHORE = Hook.getter(var2, var0.get("water.geo.shore"), boolean.class);
            GET = Hook.virt(var1, var0.get("water.get"), var0.get("water.get.desc"));
            VALID = Hook.virt(var2, var0.get("water.geo.valid"), "()Z");
         } catch (Throwable var3) {
            throw new ExceptionInInitializerError(var3);
         }
      }
   }

   private abstract static class Buffered extends MethodVisitor {
      final MethodVisitor out;
      int state;
      int var;
      String fOwner;
      String fName;
      String fDesc;
      String mOwner;
      String mName;
      String mDesc;

      Buffered(MethodVisitor var1) {
         super(589824, var1);
         this.out = var1;
      }

      abstract boolean isLookup(int var1, String var2, String var3, String var4);

      abstract boolean isSquare(int var1, String var2, String var3);

      abstract void edit(Label var1);

      void flush() {
         if (this.state >= 1) {
            this.out.visitVarInsn(25, this.var);
         }

         if (this.state >= 2) {
            this.out.visitFieldInsn(180, this.fOwner, this.fName, this.fDesc);
         }

         if (this.state >= 3) {
            this.out.visitMethodInsn(182, this.mOwner, this.mName, this.mDesc, false);
         }

         this.state = 0;
      }

      public void visitVarInsn(int var1, int var2) {
         this.flush();
         if (var1 == 25) {
            this.state = 1;
            this.var = var2;
         } else {
            this.out.visitVarInsn(var1, var2);
         }
      }

      public void visitFieldInsn(int var1, String var2, String var3, String var4) {
         if (this.state == 1 && this.isSquare(var1, var2, var3)) {
            this.state = 2;
            this.fOwner = var2;
            this.fName = var3;
            this.fDesc = var4;
         } else {
            this.flush();
            this.out.visitFieldInsn(var1, var2, var3, var4);
         }
      }

      public void visitMethodInsn(int var1, String var2, String var3, String var4, boolean var5) {
         boolean var6 = this.isLookup(var1, var2, var3, var4);
         if (this.state == 2 && var6 && !var5) {
            this.state = 3;
            this.mOwner = var2;
            this.mName = var3;
            this.mDesc = var4;
         } else {
            this.flush();
            this.out.visitMethodInsn(var1, var2, var3, var4, var5);
         }
      }

      public void visitJumpInsn(int var1, Label var2) {
         if (this.state == 3 && var1 == 198) {
            this.edit(var2);
         }

         this.flush();
         this.out.visitJumpInsn(var1, var2);
      }

      public void visitInsn(int var1) {
         this.flush();
         this.out.visitInsn(var1);
      }

      public void visitIntInsn(int var1, int var2) {
         this.flush();
         this.out.visitIntInsn(var1, var2);
      }

      public void visitTypeInsn(int var1, String var2) {
         this.flush();
         this.out.visitTypeInsn(var1, var2);
      }

      public void visitInvokeDynamicInsn(String var1, String var2, Handle var3, Object... var4) {
         this.flush();
         this.out.visitInvokeDynamicInsn(var1, var2, var3, var4);
      }

      public void visitLabel(Label var1) {
         this.flush();
         this.out.visitLabel(var1);
      }

      public void visitLdcInsn(Object var1) {
         this.flush();
         this.out.visitLdcInsn(var1);
      }

      public void visitIincInsn(int var1, int var2) {
         this.flush();
         this.out.visitIincInsn(var1, var2);
      }

      public void visitTableSwitchInsn(int var1, int var2, Label var3, Label... var4) {
         this.flush();
         this.out.visitTableSwitchInsn(var1, var2, var3, var4);
      }

      public void visitLookupSwitchInsn(Label var1, int[] var2, Label[] var3) {
         this.flush();
         this.out.visitLookupSwitchInsn(var1, var2, var3);
      }

      public void visitMultiANewArrayInsn(String var1, int var2) {
         this.flush();
         this.out.visitMultiANewArrayInsn(var1, var2);
      }

      public void visitFrame(int var1, int var2, Object[] var3, int var4, Object[] var5) {
         this.flush();
         this.out.visitFrame(var1, var2, var3, var4, var5);
      }

      public void visitLineNumber(int var1, Label var2) {
         this.flush();
         this.out.visitLineNumber(var1, var2);
      }

      public void visitTryCatchBlock(Label var1, Label var2, Label var3, String var4) {
         this.flush();
         this.out.visitTryCatchBlock(var1, var2, var3, var4);
      }

      public void visitMaxs(int var1, int var2) {
         this.flush();
         this.out.visitMaxs(var1, var2);
      }

      public void visitEnd() {
         this.flush();
         this.out.visitEnd();
      }
   }
}
