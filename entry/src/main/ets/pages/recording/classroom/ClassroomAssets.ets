import { util } from '@kit.ArkTS';
import fs from '@ohos.file.fs';
import { DataManagerStorage } from '../../../datamanager/DataManagerStorage';
import { parseJsonCompat, stringifyJsonCompat } from '../../../utils/JsonCompat';

export type ClassroomAssetKind = 'file' | 'photo';
export interface ClassroomAsset {
  id: string;
  name: string;
  size: number;
  kind: ClassroomAssetKind;
  extension: string;
  createdAt: number;
}

export const CLASSROOM_UUID: RegExp = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const DOCUMENT_EXT: RegExp = /^(?:pdf|pptx?|docx?|xlsx?|txt|md|jpe?g|png|webp)$/;
const PHOTO_EXT: RegExp = /^(?:jpe?g|png|webp)$/;
const MAX_ASSET_BYTES: number = 8 * 1024 * 1024;
export const CLASSROOM_ASSETS_PER_KIND: number = 16;

function localFileSize(path: string): number {
  const info = fs.lstatSync(path);
  if (!info.isFile()) { throw new Error('请选择可读取的文件'); }
  return info.size;
}

function flush(path: string): void {
  const file = fs.openSync(path, fs.OpenMode.READ_WRITE);
  try { fs.fsyncSync(file.fd); } finally { fs.closeSync(file); }
}

export class ClassroomAssets {
  private root: string;
  private storage: DataManagerStorage = new DataManagerStorage();
  constructor(root: string) { this.root = root + '/assets'; }

  list(ownerId: string): ClassroomAsset[] {
    const owner = this.ownerPath(ownerId);
    if (!this.storage.exists(owner)) { return []; }
    this.ensureDirectory(owner);
    const assets: ClassroomAsset[] = [];
    for (const name of this.storage.listDir(owner)) {
      if (CLASSROOM_UUID.test(name)) {
        const asset = this.readManifest(owner + '/' + name, name);
        if (asset) { assets.push(asset); }
      } else if (name.endsWith('.pending') && CLASSROOM_UUID.test(name.slice(0, -8))) {
        const id = name.slice(0, -8);
        // A completed manifest is the receipt that the immutable bytes reached disk.
        const asset = this.readManifest(owner + '/' + name, id);
        if (asset && !this.storage.exists(owner + '/' + id)) {
          fs.renameSync(owner + '/' + name, owner + '/' + id);
          assets.push(asset);
        }
      }
    }
    return assets.sort((left: ClassroomAsset, right: ClassroomAsset): number =>
      left.createdAt - right.createdAt || left.id.localeCompare(right.id));
  }

  path(ownerId: string, asset: ClassroomAsset): string {
    if (!CLASSROOM_UUID.test(asset.id)) { throw new Error('资料编号无效'); }
    const owner = this.ownerPath(ownerId);
    this.ensureDirectory(owner);
    const directory = owner + '/' + asset.id;
    const actual = this.readManifest(directory, asset.id);
    if (actual === null || actual.extension !== asset.extension || actual.size !== asset.size) {
      throw new Error('所选资料已变化，请重新选择');
    }
    return directory + '/file.' + actual.extension;
  }

  async add(ownerId: string, source: string, displayName: string, kind: ClassroomAssetKind,
    assertLive: () => void): Promise<ClassroomAsset> {
    const name = displayName.trim().replace(/[\\/:*?"<>|\x00-\x1f\x7f]/g, '-');
    const extension = name.slice(name.lastIndexOf('.') + 1).toLowerCase();
    if (name.length > 160 || !name.includes('.') || !(kind === 'photo' ? PHOTO_EXT : DOCUMENT_EXT).test(extension)) {
      throw new Error(kind === 'photo' ? '请选择 JPG、PNG 或 WebP 格式的照片' : '请选择 PDF、Office、图片或文本资料');
    }
    const size = localFileSize(source);
    if (size < 1 || size > MAX_ASSET_BYTES) { throw new Error('单个资料需大于 0 且不超过 8 MiB'); }
    if (this.list(ownerId).filter((item: ClassroomAsset): boolean => item.kind === kind).length >= CLASSROOM_ASSETS_PER_KIND) {
      throw new Error('同类资料已达 16 项，请整理后再导入');
    }
    assertLive();
    const id = util.generateRandomUUID();
    const owner = this.ownerPath(ownerId);
    this.storage.ensureDir(owner);
    this.ensureDirectory(owner);
    const pending = owner + '/' + id + '.pending';
    const output = pending + '/file.' + extension;
    const manifest = pending + '/asset.json';
    const asset: ClassroomAsset = { id: id, name: name, kind: kind, size: size, extension: extension, createdAt: Date.now() };
    fs.mkdirSync(pending);
    try {
      const input = fs.openSync(source, fs.OpenMode.READ_ONLY);
      try {
        if (fs.statSync(input.fd).size !== size) { throw new Error('所选资料已变化，请重新选择'); }
        await fs.copyFile(input.fd, output);
      } finally { fs.closeSync(input); }
      if (localFileSize(output) !== size) { throw new Error('资料复制不完整，请重试'); }
      flush(output);
      assertLive();
      // Recheck the limit after the picker/copy yields, without counting this uncommitted copy.
      if (this.list(ownerId).filter((item: ClassroomAsset): boolean => item.kind === kind).length >= CLASSROOM_ASSETS_PER_KIND) {
        throw new Error('同类资料已达 16 项，请整理后再导入');
      }
      this.storage.writeText(manifest, stringifyJsonCompat(asset as Object));
      flush(manifest);
      fs.renameSync(pending, owner + '/' + id);
      return asset;
    } catch (error) {
      if (this.readManifest(pending, id) === null) { this.clean(pending, extension); }
      throw error as Error;
    }
  }

  remove(ownerId: string, asset: ClassroomAsset): void {
    const file = this.path(ownerId, asset);
    const directory = file.slice(0, file.lastIndexOf('/'));
    const removed = directory + '.removed';
    fs.renameSync(directory, removed);
    this.clean(removed, asset.extension);
  }

  private ownerPath(ownerId: string): string {
    if (!CLASSROOM_UUID.test(ownerId)) { throw new Error('课时或课程编号无效'); }
    return this.root + '/' + ownerId;
  }

  private ensureDirectory(owner: string): void {
    if (!fs.lstatSync(this.root).isDirectory() || !fs.lstatSync(owner).isDirectory()) {
      throw new Error('课堂资料目录不可用');
    }
  }

  private readManifest(directory: string, id: string): ClassroomAsset | null {
    try {
      if (!fs.lstatSync(directory).isDirectory() ||
        !fs.lstatSync(directory + '/asset.json').isFile()) { return null; }
      const raw = this.storage.readText(directory + '/asset.json');
      if (!raw || raw.length > 4096) { return null; }
      const asset = parseJsonCompat<ClassroomAsset>(raw);
      if (!asset || asset.id !== id || typeof asset.name !== 'string' || !asset.name ||
        !Number.isSafeInteger(asset.createdAt) || !Number.isSafeInteger(asset.size) ||
        asset.size < 1 || asset.size > MAX_ASSET_BYTES || typeof asset.extension !== 'string' ||
        (asset.kind !== 'photo' && asset.kind !== 'file') ||
        !(asset.kind === 'photo' ? PHOTO_EXT : DOCUMENT_EXT).test(asset.extension) ||
        localFileSize(directory + '/file.' + asset.extension) !== asset.size) { return null; }
      return asset;
    } catch (error) { return null; }
  }

  private clean(directory: string, extension: string): void {
    try { fs.unlinkSync(directory + '/asset.json'); } catch (error) {}
    try { fs.unlinkSync(directory + '/file.' + extension); } catch (error) {}
    try { fs.rmdirSync(directory); } catch (error) {}
  }
}
