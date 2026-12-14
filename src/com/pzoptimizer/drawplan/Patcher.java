package com.pzoptimizer.drawplan;

import java.util.Properties;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassVisitor;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.MethodVisitor;

public final class Patcher {
   static final String HOOK = "com/pzoptimizer/drawplan/Hook";
   static final String DEPTH = "com/pzoptimizer/drawplan/Depth";
   static final String O = "Ljava/lang/Object;";
   public static final int DEPTH_OFF = 0;
   public static final int DEPTH_NO_NAMES = -1;
   public static final int DEPTH_SHAPE = -2;
   public static final int TILES_MAIN = 0;
   public static final int TILES_ALT = 1;

   private Patcher() {
   }

   static String depthMethod(ClassReader var0, final Patcher.Names var1, final String var2, final String var3) {
      final String var4 = var1.get("gl.class");
      final String var5 = var1.get("gl.depthFunc");
      StringBuilder[] var10000 = new StringBuilder[1];
      final String[] var6 = new String[2];
      final int[] var7 = new int[1];
      var0.accept(new ClassVisitor(589824) {
         public MethodVisitor visitMethod(int var1x, final String var2x, final String var3x, String var4x, String[] var5x) {
            final StringBuilder var6x = new StringBuilder();
            return new MethodVisitor(589824) {
               public void visitMethodInsn(int var1x, String var2xx, String var3xx, String var4xx, boolean var5xx) {
                  if (var1x == 184 && var2xx.equals(var4) && var3xx.equals(var5) && var4xx.equals("(I)V")) {
                     var6x.append('D');
                  }

                  if (var2xx.equals(var1.cell) && var3xx.equals(var2) && var4xx.equals(var3)) {
                     var6x.append('L');
                  }
               }

               public void visitEnd() {
                  if (var6x.indexOf("L") >= 0) {
                     var7[0]++;
                     var6[0] = var2x + var3x;
                     var6[1] = var6x.toString();
                  }
               }
            };
         }
      }, 0);
      return var7[0] == 1 && "DLD".equals(var6[1]) ? var6[0] : null;
   }

   static int playerSlot(String var0) {
      if (var0 != null && var0.startsWith("(") && var0.endsWith("IJ)V")) {
         String var1 = var0.substring(1, var0.length() - 4);
         int var2 = 1;

         for (int var3 = 0; var3 < var1.length(); var2++) {
            if (var1.charAt(var3) != 'L') {
               return -1;
            }

            int var4 = var1.indexOf(59, var3);
            if (var4 < 0) {
               return -1;
            }

            var3 = var4 + 1;
         }

         return var2;
      } else {
         return -1;
      }
   }

   static boolean accepted(String[] var0, String var1) {
      String[] var5 = var0;
      int var4 = var0.length;

      for (int var3 = 0; var3 < var4; var3++) {
         String var2 = var5[var3];
         if (var2.equals(var1)) {
            return true;
         }
      }

      return false;
   }

   public static byte[] apply(byte[] var0, final Patcher.Names var1, int[] var2) {
      ClassReader var3 = new ClassReader(var0);
      if (!var3.getClassName().equals(var1.cell)) {
         throw new IllegalStateException("class is " + var3.getClassName() + ", expected " + var1.cell);
      }

      final String var4 = var1.get("cell.tiles");
      final String var5 = var1.get("cell.players");
      final String var6 = var1.get("cell.players.desc");
      final String var7 = var1.get("cell.level");
      final String var8 = var1.get("cell.level.desc");
      final String[] var9 = var1.tilesDescs();
      int var10 = !Depth.ITEM ? 0 : (!var1.hasDepth() ? -1 : 1);
      final String var11 = var10 == 1 ? depthMethod(var3, var1, var7, var8) : null;
      final String var12 = var11 == null ? null : var1.get("gl.class");
      final String var13 = var11 == null ? null : var1.get("gl.depthFunc");
      ClassWriter var14 = new ClassWriter(1);
      final int[] var15 = new int[7];
      final int[] var16 = new int[]{-1, -1};
      var3.accept(new ClassVisitor(589824, var14) {
         public MethodVisitor visitMethod(int var1x, String var2x, String var3x, String var4x, String[] var5x) {
            MethodVisitor var6x = super.visitMethod(var1x, var2x, var3x, var4x, var5x);
            final boolean var7x = var2x.equals(var4) && Patcher.accepted(var9, var3x);
            if (var7x) {
               var15[1]++;
               if ((var1x & 8) != 0) {
                  throw new IllegalStateException(var4 + " is static");
               }

               var16[0] = Patcher.playerSlot(var3x);
               var16[1] = var3x.equals(var9[0]) ? 0 : 1;
               if (var16[0] < 0) {
                  throw new IllegalStateException(var4 + " has another shape: " + var3x);
               }
            }

            if (var2x.equals(var7) && var3x.equals(var8)) {
               var15[3]++;
               if ((var1x & 8) != 0) {
                  throw new IllegalStateException(var7 + " is static");
               }
            }

            final boolean var8x = var11 != null && var11.equals(var2x + var3x);
            return new MethodVisitor(589824, var6x) {
               int depthCalls;
               int intLoad = -1;

               public void visitVarInsn(int var1x, int var2x) {
                  if (var7x && var2x == var16[0] && var1x == 54) {
                     throw new IllegalStateException("playerIndex is reassigned in " + var4);
                  }

                  super.visitVarInsn(var1x, var2x);
                  if (var1x == 21) {
                     this.intLoad = var2x;
                  }
               }

               public void visitIincInsn(int var1x, int var2x) {
                  if (var7x && var1x == var16[0]) {
                     throw new IllegalStateException("playerIndex is reassigned in " + var4);
                  }

                  super.visitIincInsn(var1x, var2x);
               }

               public void visitMethodInsn(int var1x, String var2x, String var3x, String var4xx, boolean var5xx) {
                  if ("com/pzoptimizer/drawplan/Hook".equals(var2x) || "com/pzoptimizer/drawplan/Depth".equals(var2x)) {
                     var15[0]++;
                  }

                  if (var8x && var1x == 184 && var2x.equals(var12) && var3x.equals(var13) && var4xx.equals("(I)V")) {
                     super.visitMethodInsn(184, "com/pzoptimizer/drawplan/Depth", this.depthCalls++ == 0 ? "in" : "out", "(I)I", false);
                     var15[6]++;
                  }

                  if (!var2x.equals(var1.cell) || !var3x.equals(var7) || !var4xx.equals(var8)) {
                     super.visitMethodInsn(var1x, var2x, var3x, var4xx, var5xx);
                     if (var7x && (var1x == 182 || var1x == 183) && var2x.equals(var1.cell) && var3x.equals(var5) && var4xx.equals(var6)) {
                        var15[2]++;
                        if (this.intLoad != var16[0]) {
                           throw new IllegalStateException(var5 + " in " + var4 + " is not called with playerIndex (local " + var16[0] + ")");
                        }

                        super.visitVarInsn(25, 0);
                        super.visitVarInsn(21, var16[0]);
                        super.visitMethodInsn(184, "com/pzoptimizer/drawplan/Hook", "fork", "(Ljava/lang/Object;I)V", false);
                     }
                  } else if (var1x != 182 && var1x != 183) {
                     var15[5]++;
                     super.visitMethodInsn(var1x, var2x, var3x, var4xx, var5xx);
                  } else {
                     var15[4]++;
                     super.visitMethodInsn(184, "com/pzoptimizer/drawplan/Hook", "level", "(Ljava/lang/Object;ILjava/lang/Object;I)V", false);
                  }
               }
            };
         }
      }, 0);
      if (var15[0] != 0) {
         throw new Patcher.Already(var1.cell + " already calls com/pzoptimizer/drawplan/Hook");
      }

      if (var15[1] != 1) {
         throw new IllegalStateException("expected 1 " + var4 + String.join(" or ", var9) + " method, found " + var15[1]);
      }

      if (var15[2] != 1) {
         throw new IllegalStateException("expected 1 " + var5 + " call in " + var4 + ", found " + var15[2]);
      }

      if (var15[3] != 1) {
         throw new IllegalStateException("expected 1 " + var7 + var8 + " method, found " + var15[3]);
      }

      if (var15[4] == 1 && var15[5] == 0) {
         if (var11 != null && var15[6] != 2) {
            throw new IllegalStateException("expected 2 depth function calls around the level call, found " + var15[6]);
         }

         var2[0] = var15[2];
         var2[1] = var15[4];
         if (var2.length > 2) {
            var2[2] = var11 != null ? var15[6] : (var10 == 1 ? -2 : var10);
         }

         if (var2.length > 3) {
            var2[3] = var16[1];
         }

         return var14.toByteArray();
      } else {
         throw new IllegalStateException("expected 1 " + var7 + " call site, found " + var15[4] + " (+" + var15[5] + " of another kind)");
      }
   }

   static final class Already extends IllegalStateException {
      Already(String var1) {
         super(var1);
      }
   }

   public static final class Names {
      final Properties p;
      public final String cell;
      static final String[] KEYS = new String[]{
         "cell.class",
         "cell.tiles",
         "cell.tiles.desc",
         "cell.players",
         "cell.players.desc",
         "cell.level",
         "cell.level.desc",
         "cell.object",
         "cell.object.desc",
         "cell.square",
         "cell.square.desc",
         "cell.squareSE",
         "cell.squareSE.desc",
         "cell.outline",
         "cell.outline.desc",
         "cell.items",
         "cell.items.desc",
         "cell.frameOutline",
         "cell.perPlayer",
         "ppd.class",
         "ppd.chunks",
         "chunk.class",
         "chunk.levels",
         "chunk.cuts",
         "chunk.wx",
         "chunk.wy",
         "chunk.square",
         "chunk.square.desc",
         "levels.class",
         "levels.onScreen",
         "levels.onScreen.desc",
         "levels.items",
         "levels.frames",
         "levels.trans",
         "levels.list.desc",
         "cuts.class",
         "cuts.map",
         "map.class",
         "map.get",
         "map.get.desc",
         "ld.class",
         "ld.flags",
         "ld.level",
         "ld.owner",
         "square.class",
         "square.x",
         "square.y",
         "square.z",
         "square.chunk",
         "square.objects",
         "square.worldObjects",
         "square.hasTree",
         "object.class",
         "object.info",
         "object.square",
         "info.class",
         "info.layer",
         "info.outline",
         "layer.class",
         "layer.trans",
         "layer.transSE",
         "tree.class",
         "trees.class",
         "trees.current",
         "trees.list",
         "trees.alloc",
         "trees.alloc.desc",
         "trees.init",
         "trees.init.desc",
         "sprites.class",
         "sprites.instance",
         "sprites.generic",
         "sprites.generic.desc",
         "camera.class",
         "camera.frameState",
         "fs.class",
         "fs.offX",
         "fs.offY",
         "fs.width",
         "fs.height",
         "utils.class",
         "utils.x",
         "utils.y",
         "utils.desc",
         "world.class",
         "world.instance",
         "world.meta",
         "world.meta.desc",
         "meta.class",
         "meta.maxX",
         "meta.maxX.desc",
         "debug.class",
         "debug.instance",
         "debug.fbo",
         "dfbo.class",
         "dfbo.items",
         "opt.class",
         "opt.get",
         "opt.get.desc"
      };
      static final String[] DEPTH_KEYS = new String[]{
         "gl.class",
         "gl.depthFunc",
         "sprites.states",
         "states.class",
         "states.active",
         "states.active.desc",
         "gstate.class",
         "gstate.num",
         "glstate.class",
         "glstate.func",
         "glstate.mask",
         "glstate.test",
         "ostate.class",
         "ostate.value",
         "ostate.dirty",
         "ival.class",
         "ival.value",
         "bval.class",
         "bval.value"
      };
      static final String[] WATER_KEYS = new String[]{
         "water.sprite.class",
         "water.prep",
         "water.prep.desc",
         "water.get",
         "water.get.desc",
         "water.clear",
         "water.clear.desc",
         "water.field",
         "water.geo.class",
         "water.geo.init",
         "water.geo.init.desc",
         "water.geo.has",
         "water.geo.shore",
         "water.geo.valid"
      };

      String[] tilesDescs() {
         String var1 = this.p.getProperty("cell.tiles.desc.alt");
         String var2 = this.get("cell.tiles.desc");
         return var1 != null && !var1.trim().isEmpty() && !var1.trim().equals(var2) ? new String[]{var2, var1.trim()} : new String[]{var2};
      }

      boolean hasWater() {
         String[] var4 = WATER_KEYS;
         int var3 = WATER_KEYS.length;

         for (int var2 = 0; var2 < var3; var2++) {
            String var1 = var4[var2];
            String var5 = this.p.getProperty(var1);
            if (var5 == null || var5.trim().isEmpty()) {
               return false;
            }
         }

         return true;
      }

      boolean hasDepth() {
         String[] var4 = DEPTH_KEYS;
         int var3 = DEPTH_KEYS.length;

         for (int var2 = 0; var2 < var3; var2++) {
            String var1 = var4[var2];
            String var5 = this.p.getProperty(var1);
            if (var5 == null || var5.trim().isEmpty()) {
               return false;
            }
         }

         return true;
      }

      private Names(Properties var1) {
         this.p = var1;
         this.cell = this.get("cell.class");
      }

      public static Patcher.Names from(Properties var0) {
         Patcher.Names var1 = new Patcher.Names(var0);
         String[] var5 = KEYS;
         int var4 = KEYS.length;

         for (int var3 = 0; var3 < var4; var3++) {
            String var2 = var5[var3];
            var1.get(var2);
         }

         return var1;
      }

      public String get(String var1) {
         String var2 = this.p.getProperty(var1);
         if (var2 != null && !var2.trim().isEmpty()) {
            return var2.trim();
         } else {
            throw new IllegalArgumentException("names.properties of DrawPlan lacks " + var1);
         }
      }
   }
}
