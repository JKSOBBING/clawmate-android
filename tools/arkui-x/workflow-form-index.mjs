import { createHash } from 'node:crypto';

const digest = value => createHash('sha256').update(JSON.stringify(value)).digest('hex');

// Hash the effective definition, including only fragments that the node actually uses.
export function workflowFormIndex(source) {
  if (source.format !== 1 || !Array.isArray(source.nodes) || !source.nodes.length || !Array.isArray(source.common)) {
    throw new Error('Invalid workflow form catalog');
  }
  const fragments = source.fragments ?? {};
  function expandField(field, stack, item = false) {
    if (!field || (!item && !field.key) || !field.label || !field.kind) {
      throw new Error('Incomplete workflow field: ' + JSON.stringify(field));
    }
    const result = { ...field };
    if (field.fields) result.fields = expand(field.fields, stack);
    if (field.item) result.item = expandField(field.item, stack, true);
    if (field.kind === 'array' && !field.item) throw new Error('Missing array item: ' + field.key);
    if (field.when && (!field.when.key || !Array.isArray(field.when.values) || !field.when.values.length)) {
      throw new Error('Invalid visibility condition: ' + field.key);
    }
    return result;
  }
  function expand(fields, stack = []) {
    const result = fields.flatMap(field => {
      if (!field.ref) return [expandField(field, stack)];
      const name = field.ref;
      if (!Object.hasOwn(fragments, name) || stack.includes(name)) {
        throw new Error('Missing or recursive workflow form fragment: ' + [...stack, name].join(' -> '));
      }
      return expand(fragments[name], [...stack, name]);
    });
    for (const [index, a] of result.entries()) {
      for (const b of result.slice(index + 1).filter(field => field.key === a.key)) {
        if (!a.when || !b.when || a.when.key !== b.when.key || a.when.values.some(value => b.when.values.includes(value))) {
          throw new Error('Overlapping workflow form fields: ' + a.key);
        }
      }
    }
    return result;
  }
  const types = new Set();
  const nodes = source.nodes.map(node => {
    if (!node.type || !node.label || !Array.isArray(node.fields) || types.has(node.type)) {
      throw new Error('Invalid or duplicate workflow node type: ' + node.type);
    }
    types.add(node.type);
    const fields = expand([...source.common, ...node.fields]);
    return { type: node.type, digest: digest({ type: node.type, label: node.label, fields }) };
  });
  return { format: 1, digest: digest(nodes), nodes };
}
