// Preserve child bytes and ordering without buffering RPC lines (which can be large).
// At most one numeric diagnostic waits for the next complete line boundary.
export function diagnosticOutput(output) {
  let boundary = true;
  let pending;
  const emit = () => {
    if (pending && boundary) {
      output.write(JSON.stringify(pending) + '\n');
      pending = undefined;
    }
  };
  return {
    status(record) { pending = record; emit(); },
    data(bytes) {
      const last = bytes.lastIndexOf(10);
      if (last < 0) { output.write(bytes); if (bytes.length) boundary = false; return; }
      output.write(bytes.subarray(0, last + 1));
      boundary = true;
      emit();
      if (last + 1 < bytes.length) { output.write(bytes.subarray(last + 1)); boundary = false; }
    },
  };
}
