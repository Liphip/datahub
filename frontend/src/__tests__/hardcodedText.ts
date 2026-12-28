import ts from 'typescript';

export interface Finding { node: ts.Node; text: string; line: number }

/** Attributes whose text a person reads or hears. */
const TEXT_ATTRIBUTES = new Set(['placeholder', 'title', 'aria-label', 'label', 'alt', 'subtitle', 'description', 'hint', 'heading', 'emptyText', 'sub']);
/** Properties that carry text for the screen in lookup tables. */
const TEXT_PROPERTIES = new Set(['label', 'title', 'message', 'description', 'text', 'hint', 'help', 'placeholder', 'subtitle']);
const MESSAGE_CALLS = /^(show(Toast|Message|Error|Notice)|set\w*(Error|Message|Notice|Toast|Warning)|confirm|alert|prompt|errorMessage)$/;

/** Names and terms that are the same in every language. */
const SAME_EVERYWHERE = new Set(['DataTurntable', 'Grafana', 'Python', 'JSON', 'CSV', 'Excel', 'Cron', 'Webhook', 'Pipeline', 'Pipelines', 'Dashboard', 'UUID', 'SQL', 'Topic', 'Schema', 'Payload', 'Slack', 'device, ts']);

/** Sample input in a notation of ours: calls, `a -> b` relations, `name [unit]` and `name pattern` lines. */
const CODE_SAMPLE = /^(\w+\(\w+=|[\w.]+ -> |\w+\s+\w+ \[\w+\]|[\w.]+ \w+ \^)/;

/** Text for a person, as opposed to codes, identifiers, addresses and sample values. */
export function isProse(raw: string): boolean {
  const text = raw.replace(/\s+/g, ' ').replace(/\.{3}\s*$/, '').trim();
  if (!/\p{L}{3,}/u.test(text) || SAME_EVERYWHERE.has(text.replace(/[:.…*]+$/, ''))) return false;
  if (/^[A-Z0-9_/ ·+-]+$/.test(text)) return false;
  if (/^(https?|wss?|mqtt|ssl|jdbc|s3|kafka|secret):/.test(text) || /^e\.g\. \S+$/.test(text)) return false;
  if (/^[{[]/.test(text) || CODE_SAMPLE.test(text)) return false;
  if (/^[A-Z][a-z]+\/[A-Z][a-z]+$/.test(text)) return true;
  // One lower-case or composed token is an identifier, a path or a value.
  if (!text.includes(' ') && (/^[a-z]/.test(text) || /[/_@.=:\\]\S/.test(text))) return false;
  return true;
}

const calleeName = (call: ts.CallExpression) =>
  ts.isIdentifier(call.expression) ? call.expression.text : ts.isPropertyAccessExpression(call.expression) ? call.expression.name.text : '';

const propertyName = (node: ts.PropertyAssignment) =>
  ts.isIdentifier(node.name) || ts.isStringLiteral(node.name) ? node.name.text : '';

/** `const typeLabels = { S3: 'S3 storage' }` */
const inTextTable = (node: ts.PropertyAssignment) =>
  ts.isVariableDeclaration(node.parent.parent) && /(labels?|titles?|texts?|hints?|messages?)$/i.test(node.parent.parent.name.getText());

const templateText = (node: ts.TemplateExpression) => [node.head.text, ...node.templateSpans.map((span) => span.literal.text)].join('…');

/** Every text in the source that reaches the screen without going through a translation. */
export function findHardcodedText(fileName: string, code: string): Finding[] {
  const source = ts.createSourceFile(fileName, code, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const findings: Finding[] = [];
  const add = (node: ts.Node, text: string) => {
    if (isProse(text)) findings.push({ node, text: text.replace(/\s+/g, ' ').trim(), line: source.getLineAndCharacterOfPosition(node.getStart()).line + 1 });
  };
  /** The strings an expression can evaluate to: branches, fallbacks and concatenations, not call arguments or conditions. */
  const values = (node: ts.Expression): void => {
    if (ts.isStringLiteralLike(node)) add(node, node.text);
    else if (ts.isTemplateExpression(node)) add(node, templateText(node));
    else if (ts.isParenthesizedExpression(node) || ts.isAsExpression(node) || ts.isNonNullExpression(node)) values(node.expression);
    else if (ts.isConditionalExpression(node)) { values(node.whenTrue); values(node.whenFalse); }
    else if (ts.isBinaryExpression(node)) {
      const op = node.operatorToken.kind;
      if (op === ts.SyntaxKind.AmpersandAmpersandToken) values(node.right);
      else if (op === ts.SyntaxKind.BarBarToken || op === ts.SyntaxKind.QuestionQuestionToken || op === ts.SyntaxKind.PlusToken) { values(node.left); values(node.right); }
    }
  };
  const visit = (node: ts.Node): void => {
    if (ts.isJsxElement(node) && /^(pre|code)$/.test(node.openingElement.tagName.getText())) return;
    if (ts.isJsxText(node)) add(node, node.text);
    else if (ts.isJsxAttribute(node) && TEXT_ATTRIBUTES.has(node.name.getText()) && node.initializer) {
      if (ts.isStringLiteral(node.initializer)) add(node.initializer, node.initializer.text);
      else if (ts.isJsxExpression(node.initializer) && node.initializer.expression) values(node.initializer.expression);
    } else if (ts.isJsxExpression(node) && node.expression && (ts.isJsxElement(node.parent) || ts.isJsxFragment(node.parent))) values(node.expression);
    else if (ts.isCallExpression(node) && MESSAGE_CALLS.test(calleeName(node))) node.arguments.forEach(values);
    else if (ts.isPropertyAssignment(node) && (TEXT_PROPERTIES.has(propertyName(node)) || inTextTable(node))) values(node.initializer);
    ts.forEachChild(node, visit);
  };
  visit(source);
  return findings.filter((f, i) => findings.findIndex((other) => other.node === f.node) === i);
}
