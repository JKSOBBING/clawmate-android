import { common } from '@kit.AbilityKit';
import { DataManagerStorage } from '../datamanager/DataManagerStorage';
import { AppLogger } from './AppLogger';
import { parseJsonCompat, stringifyJsonCompat } from './JsonCompat';
import { decodeUtf8Compat } from './TextEncodingCompat';
import { WorkflowJsonValue } from './WorkflowTypes';

export interface WorkflowFormOption {
  value: string;
  label: string;
}

export interface WorkflowFormCondition {
  key: string;
  values: string[];
}

export interface WorkflowFormField {
  key: string;
  label: string;
  kind: string;
  advanced?: boolean;
  hint?: string;
  options?: WorkflowFormOption[];
  fields?: WorkflowFormField[];
  item?: WorkflowFormField;
  min?: number;
  max?: number;
  when?: WorkflowFormCondition;
  initial?: WorkflowJsonValue;
  readOnly?: boolean;
  allowVariable?: boolean;
  required?: boolean;
}

export interface WorkflowNodeFormDefinition {
  type: string;
  label: string;
  fields: WorkflowFormField[];
}

interface SourceField extends WorkflowFormField {
  ref?: string;
  fields?: SourceField[];
  item?: SourceField;
}

interface SourceNode {
  type: string;
  label: string;
  fields: SourceField[];
}

interface CatalogSource {
  common: SourceField[];
  fragments?: Record<string, SourceField[]>;
  nodes: SourceNode[];
}

interface NodeDigest {
  type: string;
  digest: string;
}

interface CatalogIndex {
  format: number;
  digest: string;
  nodes: NodeDigest[];
}

interface CachedNode {
  digest: string;
  form: WorkflowNodeFormDefinition;
}

interface CatalogCache {
  version: number;
  entries: CachedNode[];
}

const CACHE_VERSION: number = 1;

function resolveField(field: SourceField, fragments: Record<string, SourceField[]>): SourceField {
  // Source descriptors belong to this load only; expanded descriptors are immutable to editors.
  if (field.fields) { field.fields = resolveFields(field.fields, fragments); }
  if (field.item) { field.item = resolveField(field.item, fragments); }
  return field;
}

function resolveFields(fields: SourceField[], fragments: Record<string, SourceField[]>): SourceField[] {
  let result: SourceField[] = [];
  for (let field of fields) {
    if (field.ref) {
      result = result.concat(resolveFields(fragments[field.ref], fragments));
    } else {
      result.push(resolveField(field, fragments));
    }
  }
  return result;
}

function usableField(field: WorkflowFormField): boolean {
  return !!field && typeof field.kind === 'string' && typeof field.label === 'string' &&
    (!field.fields || (Array.isArray(field.fields) && field.fields.every(usableField))) &&
    (!field.item || usableField(field.item));
}

export class WorkflowFormCatalog {
  private static index?: CatalogIndex;
  private static forms?: WorkflowNodeFormDefinition[];
  private static preparing?: Promise<void>;
  private static loading?: Promise<WorkflowNodeFormDefinition[]>;
  private static storage: DataManagerStorage = new DataManagerStorage();

  private static async readResource<T>(context: common.UIAbilityContext, name: string): Promise<T> {
    const path = 'workflows/' + name;
    let bytes: Uint8Array;
    try {
      bytes = await context.resourceManager.getRawFileContent(path);
    } catch (e) {
      bytes = context.resourceManager.getRawFileContentSync(path);
    }
    return parseJsonCompat<T>(decodeUtf8Compat(bytes));
  }

  // The normal startup path reads only the small packaged index and a completion stamp.
  static initialize(context: common.UIAbilityContext): Promise<void> {
    if (!WorkflowFormCatalog.preparing) {
      WorkflowFormCatalog.preparing = WorkflowFormCatalog.prepare(context).catch((cause: Error): void => {
        WorkflowFormCatalog.preparing = undefined;
        throw cause;
      });
    }
    return WorkflowFormCatalog.preparing;
  }

  private static async prepare(context: common.UIAbilityContext): Promise<void> {
    const index = await WorkflowFormCatalog.readResource<CatalogIndex>(context, 'node_forms.index.json');
    if (index.format !== 1 || !index.digest || !Array.isArray(index.nodes) || !index.nodes.length) {
      throw new Error('节点表单目录索引无效');
    }
    WorkflowFormCatalog.index = index;
    const cache = WorkflowFormCatalog.cachePath(context);
    const stamp = WorkflowFormCatalog.storage.readText(cache + '.ready');
    if (stamp === WorkflowFormCatalog.stamp(index) && WorkflowFormCatalog.storage.exists(cache)) { return; }
    WorkflowFormCatalog.forms = await WorkflowFormCatalog.restore(context, index);
  }

  static async load(context: common.UIAbilityContext): Promise<WorkflowNodeFormDefinition[]> {
    await WorkflowFormCatalog.initialize(context);
    if (WorkflowFormCatalog.forms) { return WorkflowFormCatalog.forms; }
    if (!WorkflowFormCatalog.loading) {
      WorkflowFormCatalog.loading = WorkflowFormCatalog.restore(context, WorkflowFormCatalog.index as CatalogIndex)
        .then((forms: WorkflowNodeFormDefinition[]): WorkflowNodeFormDefinition[] => {
          WorkflowFormCatalog.forms = forms;
          return forms;
        }).finally((): void => { WorkflowFormCatalog.loading = undefined; });
    }
    return WorkflowFormCatalog.loading;
  }

  // Editors bind their observable node type and use the shared, read-only plan directly.
  static fieldsFor(type: string): WorkflowFormField[] {
    const form = WorkflowFormCatalog.forms?.find((node: WorkflowNodeFormDefinition): boolean => node.type === type);
    return form?.fields ?? [];
  }

  private static cachePath(context: common.UIAbilityContext): string {
    return context.cacheDir + '/workflow-node-forms.json';
  }

  private static stamp(index: CatalogIndex): string {
    return CACHE_VERSION.toString() + '/' + index.digest;
  }

  private static async restore(context: common.UIAbilityContext, index: CatalogIndex): Promise<WorkflowNodeFormDefinition[]> {
    const path = WorkflowFormCatalog.cachePath(context);
    const storage = WorkflowFormCatalog.storage;
    const empty: CatalogCache = { version: CACHE_VERSION, entries: [] };
    const previous = storage.readJson<CatalogCache>(path, empty);
    let cached = new Map<string, CachedNode>();
    if (previous && previous.version === CACHE_VERSION && Array.isArray(previous.entries)) {
      for (let entry of previous.entries) {
        if (entry?.form && typeof entry.form.label === 'string' && Array.isArray(entry.form.fields) &&
          entry.form.fields.every(usableField)) { cached.set(entry.form.type, entry); }
      }
    }
    let entries: CachedNode[] = [];
    let source: CatalogSource | undefined = undefined;
    for (let declared of index.nodes) {
      const old = cached.get(declared.type);
      if (old && old.digest === declared.digest) {
        entries.push(old);
        continue;
      }
      if (!source) { source = await WorkflowFormCatalog.readResource<CatalogSource>(context, 'node_forms.json'); }
      const node = source.nodes.find((candidate: SourceNode): boolean => candidate.type === declared.type);
      if (!node) { throw new Error('节点表单缺少定义 ' + declared.type); }
      const fields = resolveFields(source.common.concat(node.fields), source.fragments ?? {});
      const form: WorkflowNodeFormDefinition = { type: node.type, label: node.label, fields: fields };
      entries.push({ digest: declared.digest, form: form });
    }
    try {
      if (source || cached.size !== entries.length) {
        const updated: CatalogCache = { version: CACHE_VERSION, entries: entries };
        storage.writeTextAtomic(path, stringifyJsonCompat(updated as Object));
      }
      const stamp = WorkflowFormCatalog.stamp(index);
      if (storage.readText(path + '.ready') !== stamp) { storage.writeTextAtomic(path + '.ready', stamp); }
    } catch (e) {
      AppLogger.warnCause('WorkflowFormCatalog', '表单缓存写入失败，本次继续使用内存中的定义', e as Error);
    }
    return entries.map((entry: CachedNode): WorkflowNodeFormDefinition => entry.form);
  }
}
