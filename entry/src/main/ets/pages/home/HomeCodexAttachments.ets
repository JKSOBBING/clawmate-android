import { util } from '@kit.ArkTS';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import fs from '@ohos.file.fs';
import { DataManagerImageResolver } from '../../datamanager/DataManagerImageResolver';
import { DataManagerPaths } from '../../datamanager/DataManagerPaths';
import { DataManagerStorage } from '../../datamanager/DataManagerStorage';
import { ChatSessionStorage } from '../../utils/ChatSessionStorage';
import { CODEX_MAX_FILE_BYTES } from '../codex/CodexTypes';

export interface CodexChatAttachments {
  paths: string[];
  notices: string[];
}

export interface HomeCodexAttachments {
  paths: string[];
  sources: string[];
  notices: string[];
}

const MAX_CHAT_IMAGES: number = 4;
const MAX_HOME_IMAGES: number = 3;
const MAX_SAFE_TOTAL_BYTES: number = 24 * 1024 * 1024;
const SESSION_ID: RegExp = /^[a-zA-Z0-9_-]{1,96}$/;
const DATA_IMAGE: RegExp = /^data:image\/(?:png|jpe?g|webp);base64,([A-Za-z0-9+/]+={0,2})$/;
const LEGACY_IMAGE: RegExp = /^(?:iVBORw0KGgo|\/9j\/|UklGR)[A-Za-z0-9+/]+={0,2}$/;
const CHAT_IMAGE_NAME: RegExp = /^image-\d+-\d+\.jpg$/;
const FILE_URI: string = 'file://';

function localPath(uri: string): string { return uri.startsWith(FILE_URI) ? uri.slice(FILE_URI.length) : uri; }

function validLocalReference(path: string): boolean {
  return !!path && !/[\\:%?#\x00-\x1f\x7f]/.test(path) &&
    !path.split('/').some((part: string): boolean => part === '..' || part === '.');
}

/** Inspect every app-managed component below filesDir without following a symbolic link. */
function managedFileSize(filesDir: string, path: string): number {
  const prefix = filesDir + '/';
  if (!path.startsWith(prefix) || !validLocalReference(path)) { throw new Error('资料文件超出授权范围'); }
  const parts = path.slice(prefix.length).split('/');
  let current = filesDir;
  for (let index = 0; index < parts.length; index++) {
    if (!parts[index]) { throw new Error('资料文件路径无效'); }
    current += '/' + parts[index];
    const stat = fs.lstatSync(current);
    if (index === parts.length - 1 && stat.isFile()) { return stat.size; }
    if (!stat.isDirectory() || index === parts.length - 1) { throw new Error('资料文件路径无效'); }
  }
  throw new Error('资料文件路径无效');
}

function readManagedImage(filesDir: string, path: string): Uint8Array {
  const size = managedFileSize(filesDir, path);
  if (size < 1 || size > CODEX_MAX_FILE_BYTES) { throw new Error('单张图片需大于 0 且不超过 8 MiB'); }
  const file = fs.openSync(path, fs.OpenMode.READ_ONLY);
  try {
    const snapshot = fs.statSync(file.fd);
    if (!snapshot.isFile() || snapshot.size !== size) { throw new Error('图片已变化'); }
    const bytes = new Uint8Array(size);
    let offset = 0;
    while (offset < size) {
      const chunk = new ArrayBuffer(Math.min(64 * 1024, size - offset));
      const count = fs.readSync(file.fd, chunk);
      if (count < 1) { throw new Error('图片读取不完整'); }
      bytes.set(new Uint8Array(chunk, 0, count), offset);
      offset += count;
    }
    return bytes;
  } finally { fs.closeSync(file); }
}

function imageExtension(bytes: Uint8Array): string {
  if (bytes.length >= 4 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) { return 'jpg'; }
  if (bytes.length >= 8 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47 &&
    bytes[4] === 0x0d && bytes[5] === 0x0a && bytes[6] === 0x1a && bytes[7] === 0x0a) { return 'png'; }
  if (bytes.length >= 12 && bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46 &&
    bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50) { return 'webp'; }
  throw new Error('仅支持 JPG、PNG 和 WebP 图片');
}

function fingerprint(bytes: Uint8Array): string {
  const digest = cryptoFramework.createMd('SHA256');
  digest.updateSync({ data: bytes });
  return new util.Base64Helper().encodeToStringSync(digest.digestSync().data);
}

/** The caller supplies only the newly saved snapshots, never history attachments or model paths. */
export function prepareCodexChatAttachments(filesDir: string, sessionId: string, imagePaths: string[],
  ensureActive: () => void): CodexChatAttachments {
  ensureActive();
  if (!SESSION_ID.test(sessionId)) { throw new Error('原会话已失效'); }
  const parent = ChatSessionStorage.sessionAssetsDir(filesDir, sessionId) + '/';
  const result: CodexChatAttachments = { paths: [], notices: [] };
  const seen = new Set<string>();
  let total = 0;
  let duplicate = false;
  for (let index = 0; index < Math.min(imagePaths.length, MAX_CHAT_IMAGES); index++) {
    ensureActive();
    try {
      const path = localPath(imagePaths[index]);
      if (!path.startsWith(parent) || !CHAT_IMAGE_NAME.test(path.slice(parent.length))) {
        throw new Error('图片不属于本轮会话');
      }
      const bytes = readManagedImage(filesDir, path);
      if (imageExtension(bytes) !== 'jpg') { throw new Error('图片快照格式无效'); }
      const digest = fingerprint(bytes);
      if (seen.has(digest)) { duplicate = true; continue; }
      if (total + bytes.byteLength > MAX_SAFE_TOTAL_BYTES) { throw new Error('图片总大小超过上限'); }
      seen.add(digest);
      total += bytes.byteLength;
      result.paths.push(FILE_URI + path);
    } catch (error) {
      result.notices.push('第 ' + (index + 1).toString() + ' 张图片不可用或超出上传上限。');
    }
  }
  if (imagePaths.length > MAX_CHAT_IMAGES) { result.notices.push('每轮最多附 4 张图片。'); }
  if (duplicate) { result.notices.push('相同图片只发送一份。'); }
  ensureActive();
  return result;
}

function sourcePath(filesDir: string, localRef: string): string {
  const path = localPath(localRef);
  if (!validLocalReference(path)) { throw new Error('资料来源无效'); }
  const normalized = path.startsWith('/') ? path :
    filesDir + (path.startsWith('gallery-log/') || path.startsWith('workflows/') ? '/' : '/workflows/') + path;
  if (!(normalized.startsWith(filesDir + '/workflows/runs/') ||
    normalized.startsWith(filesDir + '/workflows/daily-log/') || normalized.startsWith(filesDir + '/gallery-log/'))) {
    throw new Error('图片不属于本机采集资料');
  }
  return normalized;
}

function readSource(resolver: DataManagerImageResolver, filesDir: string, ref: string): Uint8Array {
  let uri = ref;
  const maxBase64Chars = Math.ceil(CODEX_MAX_FILE_BYTES * 4 / 3) + 8;
  if (ref.length <= maxBase64Chars && LEGACY_IMAGE.test(ref)) {
    const mime = ref.startsWith('iVBOR') ? 'png' : ref.startsWith('/9j/') ? 'jpeg' : 'webp';
    uri = 'data:image/' + mime + ';base64,' + ref;
  }
  if (!uri.startsWith('data:image/')) {
    const separator = ref.indexOf('#');
    const fileRef = separator < 0 ? ref : ref.slice(0, separator);
    if (separator >= 0 || /\.json$/i.test(fileRef)) {
      // Restrict both the resolver's JSON input and the binary path it returns.
      const path = sourcePath(filesDir, fileRef);
      if (!/\.json$/i.test(path) || managedFileSize(filesDir, path) > 16 * 1024 * 1024) {
        throw new Error('图片索引无效');
      }
      const resolved = resolver.resolveAll([ref])[0];
      if (resolved === undefined || !resolved.available) { throw new Error('原图不可用'); }
      uri = resolved.uri;
    }
  }
  if (uri.startsWith('data:image/')) {
    if (uri.length > maxBase64Chars + 40) { throw new Error('原图过大'); }
    const match = DATA_IMAGE.exec(uri);
    if (match === null) { throw new Error('原图格式无效'); }
    const bytes = new util.Base64Helper().decodeSync(match[1]);
    if (bytes.length < 1 || bytes.length > CODEX_MAX_FILE_BYTES) { throw new Error('原图大小无效'); }
    return bytes;
  }
  return readManagedImage(filesDir, sourcePath(filesDir, uri));
}

function persistSourceImage(target: string, bytes: Uint8Array): void {
  const file = fs.openSync(target, fs.OpenMode.CREATE | fs.OpenMode.WRITE_ONLY | fs.OpenMode.TRUNC);
  try {
    let offset = 0;
    while (offset < bytes.byteLength) {
      const chunk = bytes.slice(offset, offset + 64 * 1024).buffer as ArrayBuffer;
      const written = fs.writeSync(file.fd, chunk);
      if (written < 1) { throw new Error('截图保存不完整'); }
      offset += written;
    }
  } finally { fs.closeSync(file); }
}

function discardOwnedImage(path: string): void {
  try { fs.unlinkSync(path); } catch (ignored) {}
}

/** Copy only exact evidence references into the new chat's managed image directory. */
export async function prepareHomeCodexAttachments(filesDir: string, sessionId: string, refs: string[],
  ensureActive: () => void, sourceLabels: string[] = []): Promise<HomeCodexAttachments> {
  ensureActive();
  if (!SESSION_ID.test(sessionId)) { throw new Error('原会话已失效'); }
  const result: HomeCodexAttachments = { paths: [], sources: [], notices: [] };
  if (refs.length === 0) { return result; }
  const storage = new DataManagerStorage();
  const resolver = new DataManagerImageResolver(new DataManagerPaths(filesDir, storage), storage);
  ChatSessionStorage.ensureSessionAssetsDir(filesDir, sessionId);
  if (!fs.lstatSync(ChatSessionStorage.rootDir(filesDir)).isDirectory() ||
    !fs.lstatSync(ChatSessionStorage.assetsDir(filesDir)).isDirectory() ||
    !fs.lstatSync(ChatSessionStorage.sessionAssetsDir(filesDir, sessionId)).isDirectory()) {
    throw new Error('原会话的附件目录不可用');
  }
  const seen = new Set<string>();
  try {
    for (let index = 0; index < Math.min(refs.length, MAX_HOME_IMAGES); index++) {
      await new Promise<void>((resolve): void => { setTimeout(resolve, 0); });
      ensureActive();
      let target = '';
      const label = sourceLabels[index] || '来源 ' + (index + 1).toString();
      try {
        const bytes = readSource(resolver, filesDir, refs[index]);
        const extension = imageExtension(bytes);
        const digest = fingerprint(bytes);
        if (seen.has(digest)) {
          result.notices.push(label + ' 与另一张来源截图相同，合并为一张。');
          continue;
        }
        target = ChatSessionStorage.sessionAssetPath(filesDir, sessionId,
          'home-evidence-' + util.generateRandomUUID(true) + '.' + extension);
        persistSourceImage(target, bytes);
        seen.add(digest);
        result.paths.push(FILE_URI + target);
        result.sources.push(label);
      } catch (error) {
        if (target) { discardOwnedImage(target); }
        result.notices.push(label + ' 的截图不可用或超出上传上限。');
      }
    }
    if (refs.length > MAX_HOME_IMAGES) { result.notices.push('每次委托最多附 3 张来源截图。'); }
    ensureActive();
    return result;
  } catch (error) {
    for (const uri of result.paths) { discardOwnedImage(localPath(uri)); }
    throw error as Error;
  }
}
