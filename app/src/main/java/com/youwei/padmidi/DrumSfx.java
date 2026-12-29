package com.youwei.padmidi;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.SoundPool;

import java.io.File;

/**
 * 平板本地鼓音源（试听用）：采样来自开源鼓库 AVL Drumkits（The AVLinux Team，GPL v2），
 * 已裁掉前导静音并压成 OGG 放在 res/raw。点击鼓垫时用 SoundPool 低延迟播放，MIDI 照常发给电脑。
 */
public class DrumSfx {

    public static final String[] KIT_NAMES = {"黑珍珠原声", "红齐柏林", "手鼓打击乐"};
    public static final String KIT_CREDIT =
            "鼓音源采样来自开源鼓库 AVL Drumkits（The AVLinux Team，GPL v2）：\n"
                    + "· 黑珍珠原声：Pearl 套鼓（22″ 底鼓、Pearl 军鼓、Sabian 镲片）\n"
                    + "· 红齐柏林：Ludwig 套鼓（26″ 底鼓、Porkpie 军鼓、Zildjian 镲片）\n"
                    + "· 手鼓打击乐：Gimme A Hand 打击乐包（箱鼓、邦戈鼓、牛铃等）";

    private static final int SOUNDS = 13; // 与 DEFAULT_NAMES 下标一一对应

    private static final int[][] RAW = {
            {R.raw.bp_0, R.raw.bp_1, R.raw.bp_2, R.raw.bp_3, R.raw.bp_4, R.raw.bp_5, R.raw.bp_6,
                    R.raw.bp_7, R.raw.bp_8, R.raw.bp_9, R.raw.bp_10, R.raw.bp_11, R.raw.bp_12},
            {R.raw.rz_0, R.raw.rz_1, R.raw.rz_2, R.raw.rz_3, R.raw.rz_4, R.raw.rz_5, R.raw.rz_6,
                    R.raw.rz_7, R.raw.rz_8, R.raw.rz_9, R.raw.rz_10, R.raw.rz_11, R.raw.rz_12},
            {R.raw.pc_0, R.raw.pc_1, R.raw.pc_2, R.raw.pc_3, R.raw.pc_4, R.raw.pc_5, R.raw.pc_6,
                    R.raw.pc_7, R.raw.pc_8, R.raw.pc_9, R.raw.pc_10, R.raw.pc_11, R.raw.pc_12},
    };

    private final SoundPool pool;
    private final int[][] ids = new int[KIT_NAMES.length][SOUNDS];
    private volatile int loaded;
    private volatile int total;
    private volatile boolean ready;
    private int kit;

    public DrumSfx(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        deleteOldSynthCache(appCtx); // 清掉旧版自己合成的那批 wav 缓存

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        pool = new SoundPool.Builder().setMaxStreams(16).setAudioAttributes(attrs).build();
        pool.setOnLoadCompleteListener((soundPool, sampleId, status) -> {
            loaded++;
            if (total > 0 && loaded >= total) ready = true;
        });

        int issued = 0;
        for (int k = 0; k < KIT_NAMES.length; k++) {
            for (int s = 0; s < SOUNDS; s++) {
                ids[k][s] = pool.load(appCtx, RAW[k][s], 1);
                if (ids[k][s] != 0) issued++;
            }
        }
        total = issued;
        if (total > 0 && loaded >= total) ready = true;
    }

    private static void deleteOldSynthCache(Context ctx) {
        File dir = new File(ctx.getCacheDir(), "sfx-v1");
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) f.delete();
        }
        dir.delete();
    }

    public void setKit(int k) {
        kit = ((k % KIT_NAMES.length) + KIT_NAMES.length) % KIT_NAMES.length;
    }

    public int getKit() {
        return kit;
    }

    public void play(int soundIndex, int velocity) {
        if (!ready || soundIndex < 0 || soundIndex >= SOUNDS) return;
        int id = ids[kit][soundIndex];
        if (id == 0) return;
        float v = velocity / 127f;
        if (v > 1f) v = 1f;
        if (v < 0.05f) v = 0.05f;
        pool.play(id, v, v, 1, 0, 1f);
    }

    public void release() {
        pool.release();
    }
}