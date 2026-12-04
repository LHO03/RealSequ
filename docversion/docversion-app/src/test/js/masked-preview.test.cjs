const assert = require('node:assert/strict');
const { createHash, webcrypto } = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

// Exercise the actual inline helpers without running the page's DOM setup.
const page = fs.readFileSync(
  path.resolve(__dirname, '../../main/resources/static/index.html'), 'utf8');
const start = page.indexOf('function maskedPreviewState(');
const end = page.indexOf('function setupMaskedPreviews(', start);
assert.ok(start >= 0 && end > start, 'masked preview helpers exist');

let preview;
const context = vm.createContext({
  API: '/api/documents',
  api: async () => ({ ok: true, json: async () => preview }),
  crypto: webcrypto,
  TextEncoder,
  Uint8Array
});
vm.runInContext(page.slice(start, end), context);
const originStart = page.indexOf('function hasDeltaOverlap(');
const originEnd = page.indexOf('function deltaOverlapNote(', originStart);
assert.ok(originStart >= 0 && originEnd > originStart, 'delta provenance helpers exist');
vm.runInContext(page.slice(originStart, originEnd), context);

async function main() {
  const text = '한😀12345\n끝';
  const ai = context.aiMaskSpans(text, [{ start: 2, end: 5 }]);
  const rule = context.ruleMaskSpans(text, [{ matchOffset: 3, matchLength: 3 }]);
  assert.equal(JSON.stringify(ai), JSON.stringify(rule), 'AI codepoints map to rule UTF-16 offsets');
  assert.equal(context.maskSourceRange(text, 0, text.length, ai), '한😀███45\n끝');

  const overlapping = context.aiMaskSpans(text, [
    { start: 2, end: 5 }, { start: 4, end: 7 }
  ]);
  assert.equal(context.maskSourceRange(text, 0, text.length, overlapping), '한😀█████\n끝');
  assert.throws(() => context.aiMaskSpans(text, [{ start: -1, end: 2 }]));
  assert.throws(() => context.aiMaskSpans(text, [{ start: 2, end: 99 }]));
  assert.throws(() => context.ruleMaskSpans(text, [{ matchOffset: 3, matchLength: 99 }]));

  const documentText = 'email: sender@example.org\n주민등록번호: 0407244\ntest\n684088\n';
  const emailStart = documentText.indexOf('sender@example.org');
  const residentStart = documentText.indexOf('0407244');
  const residentEnd = residentStart + '0407244\ntest\n684088'.length;
  const cp = offset => Array.from(documentText.slice(0, offset)).length;
  const sha = createHash('sha256').update(documentText, 'utf8').digest('hex');
  const residentFinding = { start: cp(residentStart), end: cp(residentEnd) };
  const emailFinding = { matchOffset: emailStart, matchLength: 'sender@example.org'.length };
  const combinedScan = {
    status: 'COMPLETED', textSha256: sha, policyMode: 'SHADOW',
    ai: { status: 'COMPLETED', coverage: { complete: true }, findings: [residentFinding] },
    rule: { status: 'COMPLETED', verdict: 'SENSITIVE', findings: [emailFinding] },
    shadowPolicy: { coverage: 'COMPLETE', evidenceCoordinateSystem: 'UNICODE_CODE_POINT',
      evidenceTruncated: false, evidenceTotal: 1,
      evidence: [{ ...residentFinding, disposition: 'IGNORE' }] }
  };
  assert.equal(context.maskedPreviewState(combinedScan, 'FULL'), null);
  const combinedSpans = context.combinedMaskSpans(combinedScan, documentText);
  const combinedText = context.maskSourceRange(documentText, 0, documentText.length, combinedSpans);
  assert.ok(!combinedText.includes('sender@example.org'));
  assert.ok(!combinedText.includes('0407244'));
  assert.ok(!combinedText.includes('test'));
  assert.ok(!combinedText.includes('684088'));
  assert.match(combinedText, /주민등록번호:/);

  const policyOnly = { ...combinedScan,
    ai: { ...combinedScan.ai, findings: [] }, rule: { ...combinedScan.rule, findings: [] } };
  assert.equal(context.maskedPreviewState(policyOnly, 'FULL'), null);
  const policyText = context.maskSourceRange(documentText, 0, documentText.length,
    context.combinedMaskSpans(policyOnly, documentText));
  assert.ok(!policyText.includes('0407244'), 'ignored policy candidate is still masked');
  const labelOnly = { ...combinedScan,
    ai: { ...combinedScan.ai, findings: [] },
    rule: { ...combinedScan.rule, findings: [] },
    shadowPolicy: { ...combinedScan.shadowPolicy, evidenceTotal: 0, evidence: [] } };
  const labelSpans = context.combinedMaskSpans(labelOnly, documentText);
  const labelText = context.maskSourceRange(documentText, 0, documentText.length, labelSpans);
  assert.ok(!labelText.includes('0407244'), 'explicit field masks a number missed by all detectors');
  assert.ok(!labelText.includes('test'));
  assert.ok(!labelText.includes('684088'));
  assert.match(labelText, /email: sender@example.org/, 'outside the field remains visible');
  const arbitraryInsertion = '주민등록번호: 0407244\nanythingInserted\n684088\n\nnext paragraph';
  const arbitraryMasked = context.maskSourceRange(arbitraryInsertion, 0,
    arbitraryInsertion.length, context.explicitResidentFieldSpans(arbitraryInsertion));
  assert.ok(!arbitraryMasked.includes('anythingInserted'));
  assert.match(arbitraryMasked, /next paragraph/);
  const aliasField = 'email: 894220987272@people.example.test\n\n 민증: 040\ntest724468\ntest4088test\n\nnext paragraph';
  const aliasMasked = context.maskSourceRange(aliasField, 0, aliasField.length,
    context.explicitResidentFieldSpans(aliasField));
  assert.ok(!aliasMasked.includes('test724468'), '민증 field masks interrupted digits');
  assert.ok(!aliasMasked.includes('test4088test'), '민증 field masks inserted words');
  assert.match(aliasMasked, /894220987272@people\.example\.test/,
    'email digits outside the resident field are not treated as a resident number');
  assert.equal(context.explicitResidentFieldSpans('이메일민증: 040\ntest724468\ntest4088test').length, 0,
    'an embedded alias is not a resident field label');
  assert.throws(() => context.explicitResidentFieldSpans(
    '주민등록번호: 0407244\na\nb\nc\nd\n684088'), /끝을 확인할 수 없어/);
  assert.throws(() => context.explicitResidentFieldSpans(
    '주민등록번호: ' + 'a'.repeat(201)), /끝을 확인할 수 없어/);
  const laterStart = documentText.indexOf('684088');
  const distantText = documentText + '\ntail';
  const distantWindow = { ...labelOnly,
    deltaWindows: [{ startUtf16: distantText.indexOf('tail'), endUtf16: distantText.length,
      startLine: 6, endLine: 6 }] };
  assert.equal(context.combinedMaskSpans(distantWindow, distantText, 'DELTA').length, 0,
    'a complete resident field outside the DELTA window does not disable the window');
  const crossingWindow = { ...labelOnly,
    deltaWindows: [{ startUtf16: laterStart, endUtf16: documentText.length,
      startLine: 4, endLine: 4 }] };
  const crossingSpans = context.combinedMaskSpans(crossingWindow, documentText, 'DELTA');
  assert.throws(() => context.maskedRanges(crossingWindow, 'DELTA', documentText,
    crossingSpans), /일치하지 않습니다/);
  assert.match(context.maskedPreviewState({ ...combinedScan,
    shadowPolicy: { ...combinedScan.shadowPolicy, coverage: 'PARTIAL' } }, 'FULL'), /불완전/);
  assert.match(context.maskedPreviewState({ ...combinedScan,
    shadowPolicy: { ...combinedScan.shadowPolicy, evidenceTruncated: true } }, 'FULL'), /불완전/);
  assert.match(context.maskedPreviewState({ ...combinedScan,
    ai: { ...combinedScan.ai, status: 'FAILED' } }, 'FULL'), /완료되지 않은/);
  assert.match(context.maskedPreviewState({ ...combinedScan,
    deltaInputPolicy: 'ADDED_LINES_V0' }, 'DELTA'), /이전 변경분/);
  assert.throws(() => context.combinedMaskSpans({ ...combinedScan,
    shadowPolicy: { ...combinedScan.shadowPolicy,
      evidence: [{ start: 999, end: 1000 }] } }, documentText));

  const delta = '앞부분\nsecret\n뒷부분';
  const secretStart = delta.indexOf('secret');
  const secretSpan = [{ start: secretStart, end: secretStart + 6 }];
  const scan = { deltaWindows: [{
    startUtf16: secretStart, endUtf16: secretStart + 6, startLine: 2, endLine: 2
  }] };
  const ranges = context.maskedRanges(scan, 'DELTA', delta, secretSpan);
  assert.equal(ranges.length, 1);
  assert.equal(context.maskSourceRange(delta, ranges[0].start, ranges[0].end, secretSpan), '██████');
  assert.throws(() => context.maskedRanges(scan, 'DELTA', delta, [{ start: 0, end: 1 }]));

  const changed = { deltaInputPolicy: 'OVERLAP_V1', deltaChangedRanges: [{
    startUtf16: 4, endUtf16: 7, startCodePoint: 3, endCodePoint: 6
  }] };
  assert.match(context.deltaOriginChip(changed, 'DELTA', 1, 2, 'CODE_POINT'), /주변 기존 내용/);
  assert.match(context.deltaOriginChip(changed, 'DELTA', 4, 5, 'CODE_POINT'), /변경 지점/);
  assert.match(context.deltaOriginChip(changed, 'DELTA', 1, 2, 'UTF16'), /주변 기존 내용/);
  assert.match(context.deltaOriginChip(changed, 'DELTA', 5, 6, 'UTF16'), /변경 지점/);
  assert.match(context.deltaOriginChip({}, 'DELTA', 1, 2, 'CODE_POINT'), /변경 여부 미기록/);

  const sha256 = createHash('sha256').update(text, 'utf8').digest('hex');
  preview = { available: true, complete: true, truncated: false, text };
  assert.equal(await context.verifiedPreviewText('file', 'version', sha256), text);
  await assert.rejects(context.verifiedPreviewText('file', 'version', '0'.repeat(64)), /일치하지 않습니다/);
  preview = { ...preview, truncated: true };
  await assert.rejects(context.verifiedPreviewText('file', 'version', sha256), /완전하지 않습니다/);
  preview = { ...preview, truncated: false, complete: false };
  await assert.rejects(context.verifiedPreviewText('file', 'version', sha256), /완전하지 않습니다/);
  console.log('masked preview checks passed');
}

main().catch(error => { console.error(error); process.exitCode = 1; });
