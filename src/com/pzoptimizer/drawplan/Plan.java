package com.pzoptimizer.drawplan;

import java.util.Arrays;
import java.util.List;

final class Plan {
   static final byte NONE = 0;
   static final byte OFF = 1;
   static final byte EMPTY = 2;
   static final byte PLAN = 3;
   Object chunk;
   volatile boolean done;
   long buildNs;
   int zLo;
   int nLev;
   byte[] kind = new byte[8];
   Object[] listI = new Object[8];
   Object[] listC = new Object[8];
   Object[] listT = new Object[8];
   int[] szI = new int[8];
   int[] szC = new int[8];
   int[] szT = new int[8];
   int[] sqFrom = new int[8];
   int[] sqTo = new int[8];
   int nSq;
   Object[] sq = new Object[32];
   int[] sqN = new int[32];
   int[] sqObj = new int[32];
   int[] sqT = new int[32];
   int[] sqSE = new int[32];
   int[] sqO = new int[32];
   boolean[] sqDry = new boolean[32];
   int nObj;
   Object[] objs = new Object[64];
   boolean[] tree = new boolean[64];
   TileParallel.TileDrawBuffer drawBuf;
   int[] objBufStart;
   int[] objBufCount;
   TileReplay.Entry[] objBufEntry;
   boolean hasWorkerDraws;

   void ensureDrawSlots(int needed) {
      if (this.objBufStart == null || this.objBufStart.length < needed) {
         int cap = Math.max(needed, this.objBufStart == null ? 64 : this.objBufStart.length * 2);
         this.objBufStart = new int[cap];
         this.objBufCount = new int[cap];
         this.objBufEntry = new TileReplay.Entry[cap];
      } else {
         Arrays.fill(this.objBufCount, 0, needed, 0);
         Arrays.fill(this.objBufEntry, 0, needed, null);
      }
   }

   void reset(Object var1) {
      this.chunk = var1;
      this.done = false;
      this.buildNs = 0L;
      this.nLev = 0;
      this.nSq = 0;
      this.nObj = 0;
      TileParallel.clearSlots(this);
   }

   void release() {
      if (this.nSq > 0) {
         Arrays.fill(this.sq, 0, Math.min(this.nSq, this.sq.length), null);
      }

      if (this.nObj > 0) {
         Arrays.fill(this.objs, 0, Math.min(this.nObj, this.objs.length), null);
      }

      for (int var1 = 0; var1 < Math.min(this.nLev, this.kind.length); var1++) {
         this.listI[var1] = null;
         this.listC[var1] = null;
         this.listT[var1] = null;
      }

      this.chunk = null;
      this.done = false;
      this.nSq = 0;
      this.nObj = 0;
      TileParallel.clearSlots(this);
      this.nLev = 0;
   }

   private void levels(int var1) {
      if (this.kind.length < var1) {
         int var2 = Math.max(var1, this.kind.length * 2);
         this.kind = new byte[var2];
         this.listI = new Object[var2];
         this.listC = new Object[var2];
         this.listT = new Object[var2];
         this.szI = new int[var2];
         this.szC = new int[var2];
         this.szT = new int[var2];
         this.sqFrom = new int[var2];
         this.sqTo = new int[var2];
      }
   }

   private void squares(int var1) {
      if (this.sq.length < var1) {
         int var2 = Math.max(var1, this.sq.length * 2);
         this.sq = Arrays.copyOf(this.sq, var2);
         this.sqN = Arrays.copyOf(this.sqN, var2);
         this.sqObj = Arrays.copyOf(this.sqObj, var2);
         this.sqT = Arrays.copyOf(this.sqT, var2);
         this.sqSE = Arrays.copyOf(this.sqSE, var2);
         this.sqO = Arrays.copyOf(this.sqO, var2);
         this.sqDry = Arrays.copyOf(this.sqDry, var2);
      }
   }

   private void objects(int var1) {
      if (this.objs.length < var1) {
         int var2 = Math.max(var1, this.objs.length * 2);
         this.objs = Arrays.copyOf(this.objs, var2);
         this.tree = Arrays.copyOf(this.tree, var2);
      }
   }

   private static boolean has(Object[] var0, int var1, Object var2) {
      for (int var3 = 0; var3 < var1; var3++) {
         if (var0[var3] == var2) {
            return true;
         }
      }

      return false;
   }

   void build(Hook.In input, Plan.Scratch scratch) throws Throwable {
      long started = System.nanoTime();
      int player = input.player;
      Object currentChunk = this.chunk;
      Object[] playerLevels = (Object[])Hook.B.CHUNK_LEVELS.invokeExact((Object)currentChunk);
      Object renderLevels = playerLevels != null && player < playerLevels.length ? playerLevels[player] : null;
      if (renderLevels != null) {
         Object chunkCuts = (Object)Hook.B.CHUNK_CUTS.invokeExact((Object)currentChunk);
         Object cutsByLevel = chunkCuts == null ? null : (Object)Hook.B.CUTS_MAP.invokeExact((Object)chunkCuts);
         int lowLevel = input.zLo;
         int highLevel = input.zHi;
         this.zLo = lowLevel;
         this.levels(highLevel - lowLevel + 1);
         this.nLev = highLevel - lowLevel + 1;

         for (int z = lowLevel; z <= highLevel; z++) {
            int levelIndex = z - lowLevel;
            this.kind[levelIndex] = 0;
            this.sqFrom[levelIndex] = this.nSq;
            this.sqTo[levelIndex] = this.nSq;
            int firstObject = this.nObj;
            if (Hook.cancel) {
               return;
            }

            if (!(boolean)Hook.B.LV_ONSCREEN.invokeExact((Object)renderLevels, (int)z)) {
               this.kind[levelIndex] = 1;
            } else {
               List itemSquares = (List)(Object)Hook.B.LV_ITEMS.invokeExact((Object)renderLevels, (int)z);
               List cutawaySquares = (List)(Object)Hook.B.LV_FRAMES.invokeExact((Object)renderLevels, (int)z);
               List translucentSquares = (List)(Object)Hook.B.LV_TRANS.invokeExact((Object)renderLevels, (int)z);
               int itemCount = itemSquares.size();
               int cutawayCount = cutawaySquares.size();
               int translucentCount = translucentSquares.size();
               this.listI[levelIndex] = itemSquares;
               this.listC[levelIndex] = cutawaySquares;
               this.listT[levelIndex] = translucentSquares;
               this.szI[levelIndex] = itemCount;
               this.szC[levelIndex] = cutawayCount;
               this.szT[levelIndex] = translucentCount;
               if (itemCount + cutawayCount + translucentCount == 0) {
                  this.kind[levelIndex] = 2;
               } else {
                  Object cutawayLevel = cutsByLevel != null && z >= -32 && z <= 31 ? (Object)Hook.B.MAP_GET.invokeExact((Object)cutsByLevel, (int)(z + 32)) : null;
                  if (cutawayLevel != null
                     && cutawayLevel.getClass() == Hook.B.LD_CLASS
                     && (int)Hook.B.LD_LEVEL.invokeExact((Object)cutawayLevel) == z
                     && (Object)Hook.B.LD_OWNER.invokeExact((Object)cutawayLevel) == chunkCuts) {
                     byte[][] flagsByPlayer = (byte[][])Hook.B.LD_FLAGS.invokeExact((Object)cutawayLevel);
                     byte[] flags = flagsByPlayer[player];
                     int mergedCount = 0;
                     if (scratch.merged.length < itemCount + cutawayCount + translucentCount) {
                        int capacity = (itemCount + cutawayCount + translucentCount) * 2;
                        scratch.merged = new Object[capacity];
                        scratch.keys = new long[capacity];
                        scratch.sx = new int[capacity];
                        scratch.sy = new int[capacity];
                     }

                     Object[] merged = scratch.merged;
                     boolean unplannable = false;

                     for (int itemIndex = 0; itemIndex < itemCount; itemIndex++) {
                        Object itemSquare = itemSquares.get(itemIndex);
                        if (itemSquare == null) {
                           unplannable = true;
                           break;
                        }

                        merged[mergedCount++] = itemSquare;
                     }

                     for (int cutawayIndex = 0; cutawayIndex < cutawayCount && !unplannable; cutawayIndex++) {
                        Object cutawaySquare = cutawaySquares.get(cutawayIndex);
                        if (cutawaySquare == null) {
                           unplannable = true;
                           break;
                        }

                        if (!has(merged, mergedCount, cutawaySquare)) {
                           merged[mergedCount++] = cutawaySquare;
                        }
                     }

                     for (int translucentIndex = 0; translucentIndex < translucentCount && !unplannable; translucentIndex++) {
                        Object translucentSquare = translucentSquares.get(translucentIndex);
                        if (translucentSquare == null) {
                           unplannable = true;
                           break;
                        }

                        if (!has(merged, mergedCount, translucentSquare)) {
                           merged[mergedCount++] = translucentSquare;
                        }
                     }

                     if (!unplannable) {
                        long[] sortKeys = scratch.keys;
                        int[] xs = scratch.sx;
                        int[] ordered = scratch.sy;

                        for (int squareIndex = 0; squareIndex < mergedCount; squareIndex++) {
                           Object sortedSquare = merged[squareIndex];
                           int squareX = (int)Hook.B.SQ_X.invokeExact((Object)sortedSquare);
                           int squareY = (int)Hook.B.SQ_Y.invokeExact((Object)sortedSquare);
                           xs[squareIndex] = squareX;
                           ordered[squareIndex] = squareY;
                           sortKeys[squareIndex] = (long)(squareX + squareY * input.worldRight) << 32 | squareIndex;
                        }

                        Arrays.sort(sortKeys, 0, mergedCount);
                        Object lastChunk = null;
                        int baseX = 0;
                        int baseY = 0;

                        for (int order = 0; order < mergedCount; order++) {
                           if (Hook.cancel || System.nanoTime() > scratch.deadline) {
                              Arrays.fill(merged, 0, mergedCount, null);
                              return;
                           }

                           int mergedIndex = (int)sortKeys[order];
                           Object square = merged[mergedIndex];
                           if ((int)Hook.B.SQ_Z.invokeExact((Object)square) == z) {
                              Object squareChunk = (Object)Hook.B.SQ_CHUNK.invokeExact((Object)square);
                              if (squareChunk != null) {
                                 if (squareChunk != lastChunk) {
                                    lastChunk = squareChunk;
                                    baseX = (int)Hook.B.CHUNK_WX.invokeExact((Object)squareChunk) * 8;
                                    baseY = (int)Hook.B.CHUNK_WY.invokeExact((Object)squareChunk) * 8;
                                 }

                                 int worldX = xs[mergedIndex];
                                 int worldY = ordered[mergedIndex];
                                 int localX = worldX - baseX;
                                 int localY = worldY - baseY;
                                 if ((flags[localX + localY * 8] & 1) != 0 && onScreen(input, square, worldX, worldY, z)) {
                                    List objectsOnSquare = (List)(Object)Hook.B.SQ_OBJECTS.invokeExact((Object)square);
                                    int objectCount = objectsOnSquare.size();
                                    int objectStart = this.nObj;
                                    int translucentCountOnSquare = 0;
                                    int southEastCount = 0;
                                    int outlineCount = 0;
                                    this.objects(objectStart + objectCount);
                                    if (scratch.se.length < objectCount) {
                                       scratch.se = new Object[objectCount * 2];
                                       scratch.out = new Object[objectCount * 2];
                                       scratch.seTree = new boolean[objectCount * 2];
                                    }

                                    for (int objectIndex = 0; objectIndex < objectCount; objectIndex++) {
                                       Object object = objectsOnSquare.get(objectIndex);
                                       if (object == null) {
                                          unplannable = true;
                                          break;
                                       }

                                       Object[] renderInfo = (Object[])Hook.B.OBJ_INFO.invokeExact((Object)object);
                                       Object playerInfo = renderInfo != null && player < renderInfo.length ? renderInfo[player] : null;
                                       if (playerInfo != null) {
                                          Object layer = (Object)Hook.B.INFO_LAYER.invokeExact((Object)playerInfo);
                                          if (layer == Hook.B.L_TRANS) {
                                             this.objs[objectStart + translucentCountOnSquare] = object;
                                             this.tree[objectStart + translucentCountOnSquare] = Hook.B.TREE_CLASS.isInstance(object);
                                             translucentCountOnSquare++;
                                          } else if (layer == Hook.B.L_TRANS_SE) {
                                             scratch.se[southEastCount] = object;
                                             scratch.seTree[southEastCount] = Hook.B.TREE_CLASS.isInstance(object);
                                             southEastCount++;
                                          }

                                          if ((boolean)Hook.B.INFO_OUTLINE.invokeExact((Object)playerInfo)) {
                                             scratch.out[outlineCount++] = object;
                                          }
                                       }
                                    }

                                    if (unplannable) break;

                                    this.objects(objectStart + translucentCountOnSquare + southEastCount + outlineCount);

                                    for (int southEastIndex = 0; southEastIndex < southEastCount; southEastIndex++) {
                                       this.objs[objectStart + translucentCountOnSquare + southEastIndex] = scratch.se[southEastIndex];
                                       this.tree[objectStart + translucentCountOnSquare + southEastIndex] = scratch.seTree[southEastIndex];
                                       scratch.se[southEastIndex] = null;
                                    }

                                    for (int outlineIndex = 0; outlineIndex < outlineCount; outlineIndex++) {
                                       this.objs[objectStart + translucentCountOnSquare + southEastCount + outlineIndex] = scratch.out[outlineIndex];
                                       this.tree[objectStart + translucentCountOnSquare + southEastCount + outlineIndex] = false;
                                       scratch.out[outlineIndex] = null;
                                    }

                                    this.nObj = objectStart + translucentCountOnSquare + southEastCount + outlineCount;
                                    this.squares(this.nSq + 1);
                                    this.sq[this.nSq] = square;
                                    this.sqN[this.nSq] = objectCount;
                                    this.sqObj[this.nSq] = objectStart;
                                    this.sqT[this.nSq] = translucentCountOnSquare;
                                    this.sqSE[this.nSq] = southEastCount;
                                    this.sqO[this.nSq] = outlineCount;
                                    this.sqDry[this.nSq] = input.water && translucentCountOnSquare + southEastCount + outlineCount > 0 && Water.plannedDry(square);
                                    this.nSq++;
                                 }
                              }
                           }
                        }
                        Arrays.fill(merged, 0, mergedCount, null);
                        if (unplannable) {
                           Arrays.fill(this.sq, this.sqFrom[levelIndex], this.nSq, null);
                           Arrays.fill(this.objs, firstObject, this.nObj, null);
                           this.nSq = this.sqFrom[levelIndex];
                           this.nObj = firstObject;
                        } else {
                           this.sqTo[levelIndex] = this.nSq;
                           this.kind[levelIndex] = PLAN;
                        }
                     }
                  }
               }
            }
         }

         TileParallel.recordChunk(this, player);
         this.buildNs = System.nanoTime() - started;
         this.done = true;
      }
   }

   private static boolean onScreen(Hook.In input, Object square, int x, int y, int z) throws Throwable {
      float screenX = (float)Hook.B.UTILS_X.invokeExact((float)x, (float)y, (float)z, (int)0);
      float screenY = (float)Hook.B.UTILS_Y.invokeExact((float)x, (float)y, (float)z, (int)0);
      screenX -= input.offX;
      screenY -= input.offY;
      if ((boolean)Hook.B.SQ_HAS_TREE.invokeExact((Object)square)) {
         if (screenX + 384.0F <= 0.0F) {
            return false;
         } else if (screenY + 64.0F <= 0.0F) {
            return false;
         } else {
            return screenX - 384.0F >= input.width ? false : !(screenY - 960.0F >= input.height);
         }
      } else if (screenX + 64.0F <= 0.0F) {
         return false;
      } else if (screenY + 64.0F <= 0.0F) {
         return false;
      } else {
         return screenX - 64.0F >= input.width ? false : !(screenY - 192.0F >= input.height);
      }
   }

   static final class Scratch {
      Object[] merged = new Object[128];
      long[] keys = new long[128];
      int[] sx = new int[128];
      int[] sy = new int[128];
      Object[] se = new Object[16];
      Object[] out = new Object[16];
      boolean[] seTree = new boolean[16];
      long deadline = Long.MAX_VALUE;
   }
}
