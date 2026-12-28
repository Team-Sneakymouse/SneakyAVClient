package com.sneakyav.client.voice;

import com.sneakyav.protocol.VoicePacket;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Takes noise out of the microphone's sound: fans, keyboards, traffic. This is RNNoise 0.1 (Jean-Marc Valin, Mozilla,
 * Xiph.Org; BSD, see licenses/RNNOISE_BSD-3-Clause.txt) in Java, so it needs no library per system: a small neural
 * network that says, every 10 ms, how much of each of 22 frequency bands is voice. Names are the original's, and so is the
 * sound, to a rounding error (DenoiserTest). It delays the voice by 10 ms. One thread's.
 */
final class Denoiser {
    /** 10 ms: half of one of our frames. */
    static final int FRAME = 480;
    private static final int WINDOW = 2 * FRAME, FREQS = FRAME + 1, BANDS = 22, CEPS = 8, DELTAS = 6, FEATURES = BANDS + 3 * DELTAS + 2;
    private static final int PITCH_MIN = 60, PITCH_MAX = 768, PITCH_FRAME = 960, PITCH_BUF = PITCH_MAX + PITCH_FRAME;
    /** Where the bands begin, in bins of 50 Hz: 0, 200, 400 Hz ... 20 kHz. */
    private static final int[] EDGES = {0, 4, 8, 12, 16, 20, 24, 28, 32, 40, 48, 56, 64, 80, 96, 112, 136, 160, 192, 240, 312, 400};
    private static final int[] SECOND_CHECK = {0, 0, 3, 2, 3, 2, 5, 2, 3, 2, 3, 2, 5, 2, 3, 2};

    private static final float[] HALF_WINDOW = new float[FRAME], DCT = new float[BANDS * BANDS], TANH = new float[201];
    private static final float[] COS = new float[WINDOW], SIN = new float[WINDOW];

    static {
        for (int i = 0; i < FRAME; i++) {
            double s = Math.sin(.5 * Math.PI * (i + .5) / FRAME);
            HALF_WINDOW[i] = (float) Math.sin(.5 * Math.PI * s * s);
        }
        for (int i = 0; i < BANDS; i++) for (int j = 0; j < BANDS; j++) {
            DCT[i * BANDS + j] = (float) (Math.cos((i + .5) * j * Math.PI / BANDS) * (j == 0 ? Math.sqrt(.5) : 1));
        }
        for (int i = 0; i < TANH.length; i++) TANH[i] = Math.round(Math.tanh(i / 25.0) * 1e6) / 1e6f;
        for (int i = 0; i < WINDOW; i++) {
            COS[i] = (float) Math.cos(-2 * Math.PI * i / WINDOW);
            SIN[i] = (float) Math.sin(-2 * Math.PI * i / WINDOW);
        }
    }

    /** The trained network, the same for every microphone. */
    private static final class Model {
        static final Model MODEL = read();
        final Layer inputDense, vad, noise, denoise, gains, voice;

        private final byte[] bytes;
        private int at;

        private Model(byte[] bytes) {
            this.bytes = bytes;
            inputDense = new Layer(42, 24, 1, false);
            vad = new Layer(24, 24, 3, true);
            noise = new Layer(90, 48, 3, true);
            denoise = new Layer(114, 96, 3, true);
            gains = new Layer(96, BANDS, 1, false);
            voice = new Layer(24, 1, 1, false);
            if (at != bytes.length) throw new IllegalStateException("rnnoise.bin has " + bytes.length + " bytes");
        }

        private static Model read() {
            try (InputStream in = Denoiser.class.getResourceAsStream("/assets/sneakyavclient/rnnoise.bin")) {
                if (in == null) throw new IllegalStateException("no rnnoise.bin");
                return new Model(in.readAllBytes());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        private float[] take(int n) {
            float[] w = new float[n];
            for (int i = 0; i < n; i++) w[i] = bytes[at++];
            return w;
        }

        /** Weights come input by input, each with one for every output: {@code gates} outputs for every neuron. */
        final class Layer {
            final int inputs, neurons;
            final float[] weights, recurrent, bias;

            Layer(int inputs, int neurons, int gates, boolean recurrent) {
                this.inputs = inputs;
                this.neurons = neurons;
                weights = take(inputs * neurons * gates);
                this.recurrent = recurrent ? take(neurons * neurons * gates) : null;
                bias = take(neurons * gates);
            }
        }
    }

    private final float[] analysis = new float[FRAME], synthesis = new float[FRAME], pitchBuf = new float[PITCH_BUF];
    private final float[][] cepstra = new float[CEPS][BANDS];
    private final float[] lastGains = new float[BANDS];
    private final float[] vadState = new float[24], noiseState = new float[48], denoiseState = new float[96];
    private int cepstrum, lastPeriod;
    private float lastGain, highPass0, highPass1;

    // room to work in, so nothing is made for every frame
    private final float[] in = new float[FRAME], window = new float[WINDOW], features = new float[FEATURES];
    private final float[] xr = new float[WINDOW], xi = new float[WINDOW], pr = new float[WINDOW], pi = new float[WINDOW];
    private final float[] tr = new float[WINDOW], ti = new float[WINDOW], binGains = new float[FREQS];
    private final float[] ex = new float[BANDS], ep = new float[BANDS], exp = new float[BANDS], bands = new float[BANDS], gains = new float[BANDS];
    private final float[] half = new float[PITCH_BUF / 2], xcorr = new float[(PITCH_MAX - 3 * PITCH_MIN) / 2], energies = new float[PITCH_MAX / 2 + 1];
    private final float[] x4 = new float[PITCH_FRAME / 4], y4 = new float[(PITCH_FRAME + PITCH_MAX - 3 * PITCH_MIN) / 4];

    Denoiser() {
        if (Model.MODEL == null) throw new IllegalStateException(); // read now, not while the player talks
    }

    /** One of our frames, in place. */
    void clean(short[] frame) {
        float[] part = new float[FRAME];
        for (int from = 0; from < VoicePacket.FRAME_SAMPLES; from += FRAME) {
            for (int i = 0; i < FRAME; i++) part[i] = frame[from + i];
            process(part);
            for (int i = 0; i < FRAME; i++) frame[from + i] = (short) Math.clamp(Math.round(part[i]), -32768, 32767);
        }
    }

    /** 10 ms of samples from -32768 to 32767, in place. Returns how likely it was voice, from 0 to 1. */
    float process(float[] samples) {
        for (int i = 0; i < FRAME; i++) { // away with what is too low to hear
            float x = samples[i], y = x + highPass0;
            highPass0 = (float) (highPass1 + (-2 * (double) x - -1.99599f * (double) y));
            highPass1 = (float) ((double) x - 0.99600f * (double) y);
            in[i] = y;
        }
        float voice = 0;
        if (analyze()) {
            voice = network();
            pitchFilter();
            for (int i = 0; i < BANDS; i++) lastGains[i] = gains[i] = Math.max(gains[i], .6f * lastGains[i]);
            perBin(gains);
            scale();
        }
        // back to sound: the spectrum of a real signal is its own mirror image
        for (int i = FREQS; i < WINDOW; i++) {
            xr[i] = xr[WINDOW - i];
            xi[i] = -xi[WINDOW - i];
        }
        transform(xr, xi);
        window[0] = xr[0];
        for (int i = 1; i < WINDOW; i++) window[i] = xr[WINDOW - i];
        window(window);
        for (int i = 0; i < FRAME; i++) samples[i] = window[i] + synthesis[i];
        System.arraycopy(window, FRAME, synthesis, 0, FRAME);
        return voice;
    }

    /** The spectra of the frame and of the voice's pitch in it, and what the network looks at. False if it's silent. */
    private boolean analyze() {
        System.arraycopy(analysis, 0, window, 0, FRAME);
        System.arraycopy(in, 0, window, FRAME, FRAME);
        System.arraycopy(in, 0, analysis, 0, FRAME);
        spectrum(xr, xi);
        correlate(ex, xr, xi, xr, xi);

        System.arraycopy(pitchBuf, FRAME, pitchBuf, 0, PITCH_BUF - FRAME);
        System.arraycopy(in, 0, pitchBuf, PITCH_BUF - FRAME, FRAME);
        downsample();
        int pitch = removeDoubling(PITCH_MAX - searchPitch());
        System.arraycopy(pitchBuf, PITCH_BUF - WINDOW - pitch, window, 0, WINDOW);
        spectrum(pr, pi);
        correlate(ep, pr, pi, pr, pi);
        correlate(exp, xr, xi, pr, pi);
        for (int i = 0; i < BANDS; i++) exp[i] = (float) (exp[i] / Math.sqrt(.001 + ex[i] * ep[i]));

        dct(bands, exp);
        System.arraycopy(bands, 0, features, BANDS + 2 * DELTAS, DELTAS);
        features[BANDS + 2 * DELTAS] -= 1.3f;
        features[BANDS + 2 * DELTAS + 1] -= 0.9f;
        features[BANDS + 3 * DELTAS] = .01f * (pitch - 300);
        float most = -2, follow = -2, energy = 0;
        for (int i = 0; i < BANDS; i++) {
            bands[i] = Math.max(most - 7, Math.max(follow - 1.5f, (float) Math.log10(1e-2 + ex[i])));
            most = Math.max(most, bands[i]);
            follow = Math.max(follow - 1.5f, bands[i]);
            energy += ex[i];
        }
        if (energy < 0.04f) return false;

        float[] now = cepstra[cepstrum], before = cepstra[(cepstrum + CEPS - 1) % CEPS], earlier = cepstra[(cepstrum + CEPS - 2) % CEPS];
        dct(now, bands);
        now[0] -= 12;
        now[1] -= 4;
        System.arraycopy(now, 0, features, 0, BANDS);
        cepstrum = (cepstrum + 1) % CEPS;
        for (int i = 0; i < DELTAS; i++) {
            features[i] = now[i] + before[i] + earlier[i];
            features[BANDS + i] = now[i] - earlier[i];
            features[BANDS + DELTAS + i] = now[i] - 2 * before[i] + earlier[i];
        }
        float variability = 0;
        for (float[] a : cepstra) {
            float least = 1e15f;
            for (float[] b : cepstra) {
                if (a == b) continue;
                float distance = 0;
                for (int k = 0; k < BANDS; k++) distance += (a[k] - b[k]) * (a[k] - b[k]);
                least = Math.min(least, distance);
            }
            variability += least;
        }
        features[BANDS + 3 * DELTAS + 1] = variability / CEPS - 2.1f;
        return true;
    }

    // ---- spectra

    private static void window(float[] x) {
        for (int i = 0; i < FRAME; i++) {
            x[i] *= HALF_WINDOW[i];
            x[WINDOW - 1 - i] *= HALF_WINDOW[i];
        }
    }

    /** Of {@link #window}, over the number of samples. */
    private void spectrum(float[] re, float[] im) {
        window(window);
        for (int i = 0; i < WINDOW; i++) re[i] = window[i] / WINDOW;
        Arrays.fill(im, 0);
        transform(re, im);
    }

    /** A Fourier transform of 960 values, in place: radix 4, 4, 4, 5 and 3, each stage putting the values in order. */
    private void transform(float[] re, float[] im) {
        float[] ar = re, ai = im, br = tr, bi = ti;
        int before = 1;
        for (int radix : new int[]{4, 4, 4, 5, 3}) {
            stage(ar, ai, br, bi, before, radix);
            before *= radix;
            float[] r = ar, i = ai;
            ar = br;
            ai = bi;
            br = r;
            bi = i;
        }
        System.arraycopy(ar, 0, re, 0, WINDOW); // five stages: it ended in the other pair
        System.arraycopy(ai, 0, im, 0, WINDOW);
    }

    private static void stage(float[] ar, float[] ai, float[] br, float[] bi, int before, int radix) {
        int apart = WINDOW / radix, after = apart / before;
        for (int k = 0; k < before; k++) for (int j = 0; j < after; j++) {
            int from = k * after + j; // Stockham: k is the part of the frequency known so far
            for (int q = 0; q < radix; q++) {
                int step = (k + q * before) * after; // the twiddle of this output, per input
                float r = 0, i = 0;
                for (int p = 0, w = 0; p < radix; p++, w = (w + step) % WINDOW) {
                    int s = k * after * radix + j + p * after;
                    r += ar[s] * COS[w] - ai[s] * SIN[w];
                    i += ar[s] * SIN[w] + ai[s] * COS[w];
                }
                br[from + q * apart] = r;
                bi[from + q * apart] = i;
            }
        }
    }

    /** How much two spectra have in common, by band; a spectrum with itself is its energy. */
    private static void correlate(float[] out, float[] ar, float[] ai, float[] br, float[] bi) {
        Arrays.fill(out, 0);
        for (int b = 0; b < BANDS - 1; b++) {
            int from = EDGES[b], size = EDGES[b + 1] - from;
            for (int j = 0; j < size; j++) {
                float part = (float) j / size, both = ar[from + j] * br[from + j] + ai[from + j] * bi[from + j];
                out[b] += (1 - part) * both;
                out[b + 1] += part * both;
            }
        }
        out[0] *= 2;
        out[BANDS - 1] *= 2;
    }

    /** Per band to per bin, into {@link #binGains}; nothing above the last band. */
    private void perBin(float[] band) {
        Arrays.fill(binGains, 0);
        for (int b = 0; b < BANDS - 1; b++) {
            int from = EDGES[b], size = EDGES[b + 1] - from;
            for (int j = 0; j < size; j++) {
                float part = (float) j / size;
                binGains[from + j] = (1 - part) * band[b] + part * band[b + 1];
            }
        }
    }

    private void scale() {
        for (int i = 0; i < FREQS; i++) {
            xr[i] *= binGains[i];
            xi[i] *= binGains[i];
        }
    }

    private static void dct(float[] out, float[] in) {
        for (int i = 0; i < BANDS; i++) {
            float sum = 0;
            for (int j = 0; j < BANDS; j++) sum += in[j] * DCT[j * BANDS + i];
            out[i] = (float) (sum * Math.sqrt(2. / 22));
        }
    }

    /** Brings out the voice's harmonics where the noise would hide them. */
    private void pitchFilter() {
        for (int i = 0; i < BANDS; i++) {
            float e = exp[i] * exp[i], g = gains[i] * gains[i];
            double r = exp[i] > gains[i] ? 1 : Math.sqrt(Math.clamp(e * (1 - g) / (.001 + g * (1 - e)), 0.0, 1.0));
            bands[i] = (float) (r * Math.sqrt(ex[i] / (1e-8 + ep[i])));
        }
        perBin(bands);
        for (int i = 0; i < FREQS; i++) {
            xr[i] += binGains[i] * pr[i];
            xi[i] += binGains[i] * pi[i];
        }
        correlate(bands, xr, xi, xr, xi);
        for (int i = 0; i < BANDS; i++) bands[i] = (float) Math.sqrt(ex[i] / (1e-8 + bands[i]));
        perBin(bands);
        scale();
    }

    // ---- the pitch

    /** The last frames at half the rate, flattened so that only the pitch stands out, into {@link #half}. */
    private void downsample() {
        int n = half.length;
        for (int i = 1; i < n; i++) half[i] = .5f * (.5f * (pitchBuf[2 * i - 1] + pitchBuf[2 * i + 1]) + pitchBuf[2 * i]);
        half[0] = .5f * (.5f * pitchBuf[1] + pitchBuf[0]);
        float[] ac = new float[5], lpc = new float[4];
        for (int k = 0; k <= 4; k++) ac[k] = dot(half, k, half, 0, n - k);
        ac[0] *= 1.0001f;
        for (int i = 1; i <= 4; i++) ac[i] -= ac[i] * (.008f * i) * (.008f * i);
        predict(lpc, ac);
        float shrink = 1;
        for (int i = 0; i < 4; i++) lpc[i] *= shrink *= .9f;
        float a = lpc[0] + .8f, b = lpc[1] + .8f * lpc[0], c = lpc[2] + .8f * lpc[1], d = lpc[3] + .8f * lpc[2], e = .8f * lpc[3];
        float m0 = 0, m1 = 0, m2 = 0, m3 = 0, m4 = 0;
        for (int i = 0; i < n; i++) {
            float x = half[i];
            half[i] = x + a * m0 + b * m1 + c * m2 + d * m3 + e * m4;
            m4 = m3;
            m3 = m2;
            m2 = m1;
            m1 = m0;
            m0 = x;
        }
    }

    private static void predict(float[] lpc, float[] ac) {
        float error = ac[0];
        if (error == 0) return;
        for (int i = 0; i < 4; i++) {
            float rr = ac[i + 1];
            for (int j = 0; j < i; j++) rr += lpc[j] * ac[i - j];
            float r = -rr / error;
            lpc[i] = r;
            for (int j = 0; j < (i + 1) >> 1; j++) {
                float one = lpc[j], two = lpc[i - 1 - j];
                lpc[j] = one + r * two;
                lpc[i - 1 - j] = two + r * one;
            }
            error -= r * r * error;
            if (error < .001f * ac[0]) return;
        }
    }

    private static float dot(float[] a, int ai, float[] b, int bi, int n) {
        float sum = 0;
        for (int i = 0; i < n; i++) sum += a[ai + i] * b[bi + i];
        return sum;
    }

    private int searchPitch() {
        int from = PITCH_MAX / 2, quarter = x4.length, lags = (PITCH_MAX - 3 * PITCH_MIN) / 4;
        for (int i = 0; i < quarter; i++) x4[i] = half[from + 2 * i];
        for (int i = 0; i < y4.length; i++) y4[i] = half[2 * i];
        for (int i = 0; i < lags; i++) xcorr[i] = dot(x4, 0, y4, i, quarter);
        int[] best = bestPitches(y4, quarter, lags);
        // again at twice the rate, near the two best only
        int first = 2 * best[0], second = 2 * best[1];
        for (int i = 0; i < xcorr.length; i++) {
            boolean close = Math.abs(i - first) <= 2 || Math.abs(i - second) <= 2;
            xcorr[i] = close ? Math.max(-1, dot(half, from, half, i, PITCH_FRAME / 2)) : 0;
        }
        int at = bestPitches(half, PITCH_FRAME / 2, xcorr.length)[0];
        int offset = at > 0 && at < xcorr.length - 1 ? between(xcorr[at - 1], xcorr[at], xcorr[at + 1]) : 0;
        return 2 * at - offset;
    }

    private static int between(float a, float b, float c) {
        return c - a > .7f * (b - a) ? 1 : a - c > .7f * (b - c) ? -1 : 0;
    }

    private int[] bestPitches(float[] y, int length, int lags) {
        float energy = 1 + dot(y, 0, y, 0, length);
        float num0 = -1, num1 = -1, den0 = 0, den1 = 0;
        int[] best = {0, 1};
        for (int i = 0; i < lags; i++) {
            if (xcorr[i] > 0) {
                float x = xcorr[i] * 1e-12f, num = x * x;
                if (num * den1 > num1 * energy) {
                    if (num * den0 > num0 * energy) {
                        num1 = num0;
                        den1 = den0;
                        best[1] = best[0];
                        num0 = num;
                        den0 = energy;
                        best[0] = i;
                    } else {
                        num1 = num;
                        den1 = energy;
                        best[1] = i;
                    }
                }
            }
            energy = Math.max(1, energy + y[i + length] * y[i + length] - y[i] * y[i]);
        }
        return best;
    }

    /** The true period, where the one found may be a multiple of it. Remembers it and how strong it is. */
    private int removeDoubling(int found) {
        int x = PITCH_MAX / 2, most = PITCH_MAX / 2, least = PITCH_MIN / 2, n = PITCH_FRAME / 2, previous = lastPeriod / 2;
        int t0 = Math.min(found / 2, most - 1), t = t0;
        float xx = dot(half, x, half, x, n), xy = dot(half, x, half, x - t0, n), yy = xx;
        energies[0] = xx;
        for (int i = 1; i <= most; i++) {
            yy = yy + half[x - i] * half[x - i] - half[x + n - i] * half[x + n - i];
            energies[i] = Math.max(0, yy);
        }
        yy = energies[t0];
        float bestXy = xy, bestYy = yy, g0 = strength(xy, xx, yy), g = g0;
        for (int k = 2; k <= 15; k++) {
            int t1 = (2 * t0 + k) / (2 * k);
            if (t1 < least) break;
            int t1b = k == 2 ? (t1 + t0 > most ? t0 : t0 + t1) : (2 * SECOND_CHECK[k] * t0 + k) / (2 * k);
            xy = .5f * (dot(half, x, half, x - t1, n) + dot(half, x, half, x - t1b, n));
            yy = .5f * (energies[t1] + energies[t1b]);
            float g1 = strength(xy, xx, yy);
            float cont = Math.abs(t1 - previous) <= 1 ? lastGain : Math.abs(t1 - previous) <= 2 && 5 * k * k < t0 ? .5f * lastGain : 0;
            float threshold = t1 < 3 * least ? Math.max(.4f, .85f * g0 - cont) : Math.max(.3f, .7f * g0 - cont);
            if (g1 > threshold) {
                bestXy = xy;
                bestYy = yy;
                t = t1;
                g = g1;
            }
        }
        bestXy = Math.max(0, bestXy);
        float gain = bestYy <= bestXy ? 1 : bestXy / (bestYy + 1);
        int offset = between(dot(half, x, half, x - t + 1, n), dot(half, x, half, x - t, n), dot(half, x, half, x - t - 1, n));
        lastGain = Math.min(gain, g);
        return lastPeriod = Math.max(PITCH_MIN, 2 * t + offset);
    }

    private static float strength(float xy, float xx, float yy) {
        return (float) (xy / Math.sqrt(1 + xx * yy));
    }

    // ---- the network

    /** From {@link #features} to {@link #gains}. Returns how likely it is voice. */
    private float network() {
        Model m = Model.MODEL;
        float[] dense = new float[24], voice = new float[1];
        dense(m.inputDense, dense, features);
        for (int i = 0; i < dense.length; i++) dense[i] = tanh(dense[i]);
        recur(m.vad, vadState, dense);
        dense(m.voice, voice, vadState);
        recur(m.noise, noiseState, dense, vadState, features);
        recur(m.denoise, denoiseState, vadState, noiseState, features);
        dense(m.gains, gains, denoiseState);
        for (int i = 0; i < BANDS; i++) gains[i] = sigmoid(gains[i]);
        return sigmoid(voice[0]);
    }

    private static void dense(Model.Layer l, float[] out, float[] in) {
        System.arraycopy(l.bias, 0, out, 0, out.length);
        add(out, 0, l.weights, 0, out.length, in);
        for (int i = 0; i < out.length; i++) out[i] /= 256;
    }

    /** {@code out[from + i]} plus every input times its weight for it. */
    private static void add(float[] out, int from, float[] weights, int at, int stride, float[] in) {
        for (int j = 0; j < in.length; j++) addOne(out, from, out.length - from, weights, at + j * stride, in[j]);
    }

    private static void addOne(float[] out, int from, int n, float[] weights, int at, float x) {
        for (int i = 0; i < n; i++) out[from + i] += weights[at + i] * x;
    }

    /** A gated recurrent layer: what it remembers in {@code state} is its output. */
    private static void recur(Model.Layer l, float[] state, float[]... inputs) {
        int n = l.neurons, stride = 3 * n, at = 0;
        float[] sums = l.bias.clone();
        for (float[] in : inputs) {
            add(sums, 0, l.weights, at, stride, in);
            at += in.length * stride;
        }
        for (int j = 0; j < n; j++) addOne(sums, 0, 2 * n, l.recurrent, j * stride, state[j]);
        for (int i = 0; i < 2 * n; i++) sums[i] = sigmoid(sums[i] / 256);
        for (int j = 0; j < n; j++) addOne(sums, 2 * n, n, l.recurrent, j * stride + 2 * n, state[j] * sums[n + j]);
        for (int i = 0; i < n; i++) state[i] = sums[i] * state[i] + (1 - sums[i]) * Math.max(0, sums[2 * n + i] / 256);
    }

    private static float tanh(float x) {
        if (!(x < 8)) return 1;
        if (!(x > -8)) return -1;
        float size = Math.abs(x);
        int i = (int) (.5f + 25 * size);
        size -= .04f * i;
        float y = TANH[i], slope = 1 - y * y;
        y += size * slope * (1 - y * size);
        return x < 0 ? -y : y;
    }

    private static float sigmoid(float x) {
        return .5f + .5f * tanh(.5f * x);
    }
}
