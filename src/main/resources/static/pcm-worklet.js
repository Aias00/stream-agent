class PcmCapture extends AudioWorkletProcessor {
  constructor() { super(); this.samples = new Int16Array(320); this.offset = 0; }
  process(inputs) {
    const input = inputs[0]?.[0];
    if (input) for (const value of input) {
      const clipped = Math.max(-1, Math.min(1, value));
      this.samples[this.offset++] = clipped < 0 ? clipped * 32768 : clipped * 32767;
      if (this.offset === 320) {
        const buffer = new ArrayBuffer(640); const view = new DataView(buffer);
        for (let i = 0; i < 320; i++) view.setInt16(i * 2, this.samples[i], true);
        this.port.postMessage(buffer, [buffer]); this.offset = 0;
      }
    }
    return true;
  }
}
registerProcessor('pcm-capture', PcmCapture);
