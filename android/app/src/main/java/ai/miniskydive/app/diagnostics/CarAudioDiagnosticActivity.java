package ai.miniskydive.app.diagnostics;

import android.Manifest;
import ai.miniskydive.app.brain.LocalSpeechEngine;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** User-initiated, foreground-only recording probe. No network, ASR or GUI actions. */
public final class CarAudioDiagnosticActivity extends Activity {
    private static final String TAG = "MSAudioDiag";
    private static final int EXPORT = 211, PERMISSION = 212, SECONDS = 5;
    private static final class Probe {
        final String name; final int source, rate, channels;
        Probe(String name, int source, int rate, int channels) {
            this.name = name; this.source = source; this.rate = rate; this.channels = channels;
        }
    }
    private static final Probe[] PROBES = {
        new Probe("VR_16k_mono", MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, 1),
        new Probe("MIC_16k_mono", MediaRecorder.AudioSource.MIC, 16000, 1),
        new Probe("VR_48k_mono", MediaRecorder.AudioSource.VOICE_RECOGNITION, 48000, 1),
        new Probe("VR_16k_stereo", MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, 2),
        new Probe("VR_16k_idx12", MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, 12),
        new Probe("RAW_16k_mono", MediaRecorder.AudioSource.UNPROCESSED, 16000, 1),
        new Probe("DEFAULT_48k_mono", MediaRecorder.AudioSource.DEFAULT, 48000, 1),
        new Probe("COMM_16k_mono", MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, 1)
    };
    private volatile boolean cancel;
    private volatile Thread worker;
    private volatile File lastRun;
    private Spinner selector;
    private Button start, stop, export;
    private TextView output;
    private CheckBox carMode, manualAsr;
    private Spinner channelChoice, gainChoice, thresholdChoice;
    private static final Integer[] GAINS={0,3,6,9,12,15,18}, THRESHOLDS={-52,-50,-48,-46,-44,-42,-40,-38};
    private Spinner options(LinearLayout root, String caption, Integer[] values, int selected) {
        TextView label=new TextView(this); label.setText(caption); root.addView(label);
        Spinner spin=new Spinner(this);
        spin.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, values));
        for(int i=0;i<values.length;i++) if(values[i]==selected) spin.setSelection(i);
        root.addView(spin); return spin;
    }
    private CarCaptureConfig saveConfig() {
        CarCaptureConfig.save(this,carMode.isChecked(),(Integer)channelChoice.getSelectedItem(),
            (Integer)gainChoice.getSelectedItem(),(Integer)thresholdChoice.getSelectedItem());
        return CarCaptureConfig.load(this);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24,24,24,24);
        scroll.addView(root);
        TextView intro = new TextView(this);
        intro.setText("车机录音诊断（不连接模型）\n停车后操作。先停止 MiniSkydive，保持原车助手正常运行。每组 5 秒，请重复说同一句话。录音仅保存在本应用，只有手动导出才会离开应用。离开页面自动停止。录音竞争可能短暂影响原车助手，请勿在驾驶或通话中测试。");
        intro.setTextSize(18);
        root.addView(intro);
        CarCaptureConfig cfg=CarCaptureConfig.load(this);
        carMode=new CheckBox(this);
        carMode.setText("正常监听使用 12 通道车机模式（重启监听后生效）"); carMode.setChecked(cfg.enabled); root.addView(carMode);
        channelChoice=options(root,"ASR 输入通道",new Integer[]{0,1,2,3},cfg.channel);
        gainChoice=options(root,"ASR 软件增益（dB）",GAINS,cfg.gainDb);
        thresholdChoice=options(root,"无音乐时语音片段 RMS 门限（原始 dBFS）",THRESHOLDS,cfg.thresholdDb);
        Button save=new Button(this); save.setText("保存车机录音设置"); root.addView(save);
        save.setOnClickListener(v->{ saveConfig(); Toast.makeText(this,"已保存；下次开启监听时生效",Toast.LENGTH_SHORT).show(); });
        manualAsr=new CheckBox(this);
        manualAsr.setText("12 通道单项测试后直接离线识别（绕过 VAD，不执行指令；文本写入报告）");
        root.addView(manualAsr);
        selector = new Spinner(this);
        String[] choices = new String[PROBES.length + 1];
        choices[0] = "标准组合（约 35–55 秒，不含通信音源）";
        for (int i=0; i<PROBES.length; i++) choices[i+1] = PROBES[i].name;
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, choices);
        selector.setAdapter(adapter); root.addView(selector);
        start = new Button(this); start.setText("开始录音诊断"); root.addView(start);
        stop = new Button(this); stop.setText("停止测试"); root.addView(stop); stop.setEnabled(false);
        export = new Button(this); export.setText("导出本次 ZIP（含录音）"); root.addView(export); export.setEnabled(false);
        output = new TextView(this); output.setTextIsSelectable(true); root.addView(output);
        setContentView(scroll);
        start.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSION);
                output.setText("请授权后再次点击开始。");
                return;
            }
            int choice = selector.getSelectedItemPosition();
            if (manualAsr.isChecked() && (choice==0 || PROBES[choice-1].channels!=12)) {
                output.setText("手动 ASR 测试请选择 VR_16k_idx12 单项。"); return;
            }
            begin(choice == 0 ? Arrays.copyOf(PROBES, PROBES.length-1) : new Probe[]{PROBES[choice-1]}, saveConfig(), manualAsr.isChecked());
        });
        stop.setOnClickListener(v -> { cancel = true; stop.setEnabled(false); });
        export.setOnClickListener(v -> {
            if (lastRun == null || worker != null) return;
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, lastRun.getName()+".zip");
            try { startActivityForResult(intent, EXPORT); }
            catch (Exception e) { output.append("\n导出失败: "+e+"；可用 debug APK 的 adb run-as 导出。"); }
        });
    }

    private void begin(Probe[] probes, CarCaptureConfig cfg, boolean directAsr) {
        if (worker != null) return;
        if (!AudioCaptureGate.tryAcquire()) {
            output.setText("MiniSkydive 的录音尚未停止，请返回主页停止运行后重试。");
            return;
        }
        cancel = false;
        start.setEnabled(false); stop.setEnabled(true); export.setEnabled(false); output.setText("");
        lastRun = null;
        worker = new Thread(() -> {
            File dir = new File(new File(getFilesDir(), "audio-diagnostics"), "run_" + System.currentTimeMillis());
            try {
                if (!dir.mkdirs()) throw new IOException("cannot create " + dir);
                lastRun = dir;
                try (PrintWriter report = new PrintWriter(new OutputStreamWriter(
                        new FileOutputStream(new File(dir, "report.txt")), StandardCharsets.UTF_8), true)) {
                    emit(report, "SDK="+Build.VERSION.SDK_INT+" device="+Build.DEVICE+" duration="+SECONDS+"s permission=granted; no app-added AEC/NS");
                    AudioManager am = (AudioManager)getSystemService(AUDIO_SERVICE);
                    for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                        emit(report, "input id="+d.getId()+" type="+d.getType()+" rates="+Arrays.toString(d.getSampleRates())
                                +" counts="+Arrays.toString(d.getChannelCounts())+" indexMasks="+Arrays.toString(d.getChannelIndexMasks()));
                    }
                    for (Probe p : probes) {
                        if (cancel) break;
                        runProbe(dir, report, p, cfg, directAsr);
                        if (!cancel) SystemClock.sleep(350);
                    }
                    emit(report, cancel ? "Cancelled (partial files may exist)." : "Finished.");
                }
            } catch (Exception e) { show("Diagnosis failed: "+e); Log.e(TAG,"diagnosis",e); }
            finally {
                AudioCaptureGate.release();
                worker = null;
                runOnUiThread(() -> { if (!isDestroyed()) { start.setEnabled(true); stop.setEnabled(false); export.setEnabled(lastRun != null); } });
            }
        }, "MSAudioDiag");
        worker.start();
    }

    private void runProbe(File dir, PrintWriter report, Probe p, CarCaptureConfig cfg, boolean directAsr) {
        AudioRecord r = null;
        String status = "complete";
        int count = 0;
        int target = p.rate * p.channels * SECONDS;
        short[] samples = new short[target];
        emit(report, "\n" + p.name + " source="+p.source+" rate="+p.rate+" ch="+p.channels);
        try {
            AudioFormat.Builder format = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(p.rate);
            int bytes = p.rate * p.channels * 2; // one second, avoids legacy positional-mask API for index mode
            if (p.channels == 12) {
                format.setChannelIndexMask(0x0fff); // Java API takes index bits, not the native 0x80000fff representation.
            } else {
                int mask = p.channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
                format.setChannelMask(mask);
                int min = AudioRecord.getMinBufferSize(p.rate, mask, AudioFormat.ENCODING_PCM_16BIT);
                emit(report,"getMinBufferSize="+min);
                if (min <= 0) throw new IllegalStateException("unsupported minBuffer="+min);
                bytes = Math.max(bytes, min*2);
            }
            if (cancel) return;
            r = new AudioRecord.Builder().setAudioSource(p.source).setAudioFormat(format.build()).setBufferSizeInBytes(bytes).build();
            emit(report,"state="+r.getState()+" session="+r.getAudioSessionId()+" actualRate="+r.getSampleRate()
                    +" actualChannels="+r.getChannelCount()+" format="+r.getFormat());
            if (r.getState()!=AudioRecord.STATE_INITIALIZED || r.getChannelCount()!=p.channels || r.getSampleRate()!=p.rate)
                throw new IllegalStateException("initialization / negotiated format mismatch");
            if (cancel) return;
            r.startRecording();
            if (r.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException("startRecording failed");
            long deadline = SystemClock.elapsedRealtime() + (SECONDS+2)*1000L, nextReport=0;
            while (!cancel && count < target && SystemClock.elapsedRealtime() < deadline) {
                int n = r.read(samples, count, Math.min(target-count, Math.max(p.channels, p.rate*p.channels/20)), AudioRecord.READ_NON_BLOCKING);
                if (n < 0) { status="read error "+n; break; }
                if (n == 0) SystemClock.sleep(15);
                else count += n;
                long now = SystemClock.elapsedRealtime();
                if (now >= nextReport) {
                    nextReport = now+1000L;
                    AudioDeviceInfo route = r.getRoutedDevice();
                    String silenced = "unknown", formats = "";
                    if (Build.VERSION.SDK_INT >= 29) {
                        AudioRecordingConfiguration active = r.getActiveRecordingConfiguration();
                        if (active != null) {
                            silenced = Boolean.toString(active.isClientSilenced());
                            formats = " client="+active.getClientFormat()+" deviceFormat="+active.getFormat();
                        }
                    }
                    emit(report, "frames="+count/p.channels+" route="+(route==null?"unknown":route.getId()+"/"+route.getType())
                            +" silenced="+silenced+formats+" ch"+(p.channels==12?cfg.channel:0)+" "+Pcm16.stats(samples,count/p.channels,p.channels,p.channels==12?cfg.channel:0));
                }
            }
            if (cancel) status="cancelled";
            else if (count < target && status.equals("complete")) status="timeout/short read";
        } catch (Exception e) {
            status=e.getClass().getSimpleName()+": "+e.getMessage();
            Log.e(TAG,p.name,e);
        } finally {
            if (r != null) {
                try { r.stop(); } catch (Exception ignored) {}
                try { r.release(); } catch (Exception ignored) {}
            }
        }
        int frames=count/p.channels;
        emit(report,"result="+status+" frames="+frames+" discarded trailing samples="+count%p.channels);
        if (frames == 0) return;
        for (int c=0;c<p.channels;c++) emit(report,"channel "+c+" "+Pcm16.stats(samples,frames,p.channels,c));
        try {
            Pcm16.wav(new File(dir,p.name+".wav"),samples,frames,p.channels,p.rate,-1);
            if (p.channels>1) for (int c=0;c<p.channels;c++)
                Pcm16.wav(new File(dir,String.format(Locale.US,"%s_ch%02d.wav",p.name,c)),samples,frames,p.channels,p.rate,c);
        } catch (IOException e) { emit(report,"WAV write failed: "+e); }
        if (directAsr && p.channels==12 && frames==p.rate*SECONDS && "complete".equals(status) && !cancel) {
            LocalSpeechEngine engine = null;
            try {
                float[] audio=CarCaptureConfig.extract(samples, frames, p.channels, cfg.channel, CarCaptureConfig.gainLinear(cfg.gainDb));
                emit(report,"Direct local ASR: channel="+cfg.channel+" gainDb="+cfg.gainDb+" bypassVAD=true; no agent action");
                short[] processed = new short[frames];
                for(int i=0;i<frames;i++) processed[i]=(short)Math.round(audio[i]*32768f);
                Pcm16.wav(new File(dir,"ASR_input.wav"),processed,frames,1,p.rate,-1);
                engine=new LocalSpeechEngine(getAssets());
                String transcript=engine.decodeFloatSamples(audio,p.rate);
                if (!cancel) {
                    // The transcript is only shown in the diagnostic UI/report, never sent to an agent or logcat.
                    String line="Direct ASR result: "+(transcript.isEmpty()?"(empty)":transcript);
                    report.println(line); show(line);
                }
            } catch (Exception | LinkageError e) { emit(report,"Direct ASR error: "+e.getClass().getSimpleName()+": "+e.getMessage()); }
            finally { if(engine!=null) engine.close(); }
        }
    }

    private void emit(PrintWriter report, String text) { report.println(text); Log.i(TAG,text); show(text); }
    private void show(String text) { runOnUiThread(() -> { if (!isDestroyed()) output.append(text+"\n"); }); }

    @Override protected void onStop() { cancel = true; super.onStop(); }
    @Override protected void onDestroy() { cancel = true; super.onDestroy(); }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request,result,data);
        if (request!=EXPORT || result!=RESULT_OK || data==null || data.getData()==null || lastRun==null) return;
        final File folder=lastRun;
        final android.net.Uri uri=data.getData();
        export.setEnabled(false);
        new Thread(() -> {
            try (OutputStream raw=getContentResolver().openOutputStream(uri,"w")) {
                if (raw==null) throw new IOException("cannot open output");
                try (ZipOutputStream zip=new ZipOutputStream(raw)) {
                    File[] files=folder.listFiles();
                    if (files==null) throw new IOException("cannot list files");
                    byte[] block=new byte[8192];
                    for (File file:files) if (file.isFile()) {
                        zip.putNextEntry(new ZipEntry(file.getName()));
                        try (InputStream in=new FileInputStream(file)) {
                            for (int n;(n=in.read(block))!=-1;) zip.write(block,0,n);
                        }
                        zip.closeEntry();
                    }
                }
                show("ZIP 导出完成");
            } catch (Exception e) { show("ZIP 导出失败: "+e); }
            finally { runOnUiThread(() -> { if (!isDestroyed() && worker==null) export.setEnabled(lastRun!=null); }); }
        },"MSAudioExport").start();
    }
}
