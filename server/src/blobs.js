import { createWriteStream, createReadStream } from 'node:fs';
import { mkdir, rm, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { pipeline } from 'node:stream/promises';

/**
 * Ciphertext blob storage for attachments.
 *
 * The server never sees the file key: the client encrypts, pads to
 * `attachmentPadBytes`, uploads, and sends the blob id plus key inside the
 * ratchet-encrypted envelope. Blobs are opaque random names on disk.
 */
export function createBlobStore({ dir }) {
  async function ensure() {
    await mkdir(dir, { recursive: true });
  }

  function pathFor(id) {
    // Ids are base64url from 128 random bits; reject anything unexpected so a
    // crafted id can never escape the directory.
    if (!/^[A-Za-z0-9_-]{16,64}$/.test(id)) throw new Error(`bad blob id ${id}`);
    return join(dir, `${id}.bin`);
  }

  /**
   * A sink for streaming an upload straight to disk.
   *
   * Attachments are tens of megabytes; buffering them in memory would cap the
   * practical upload size at whatever the host's RAM allows.
   */
  async function createSink(id) {
    await ensure();
    const target = pathFor(id);
    return { path: target, stream: createWriteStream(target, { flags: 'wx', mode: 0o600 }) };
  }

  async function write(id, source) {
    await ensure();
    const target = pathFor(id);
    await pipeline(source, createWriteStream(target, { flags: 'wx', mode: 0o600 }));
    return target;
  }

  function readStream(id) {
    return createReadStream(pathFor(id));
  }

  async function sizeOf(id) {
    try {
      const info = await stat(pathFor(id));
      return info.size;
    } catch {
      return null;
    }
  }

  async function remove(id) {
    await rm(pathFor(id), { force: true });
  }

  return { ensure, createSink, write, readStream, sizeOf, remove };
}
