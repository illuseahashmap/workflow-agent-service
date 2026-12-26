import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

test('coverage distinguishes path aliases from request and response media types', t => {
  const root = mkdtempSync(join(tmpdir(), 'openapi-coverage-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  writeFileSync(join(root, 'SampleController.java'), `
    @RestController
    @RequestMapping(path="/calls")
    class SampleController {
      @PutMapping(consumes = {"application/json", "application/*+json"}) void update() {}
      @GetMapping("/page") void page() {}
      @PostMapping(consumes = "application/octet-stream", value = "/{token}/settle") void settle() {}
      @GetMapping(path = {"/v1/{id}", "/v2/{id}"}, produces = "application/json") void detail() {}
    }
  `);
  const paths = {
    '/calls': { put: {} },
    '/calls/page': { get: {} },
    '/calls/{token}/settle': { post: {} },
    '/calls/v1/{id}': { get: {} },
    '/calls/v2/{id}': { get: {} },
  };
  const check = () => {
    const contract = join(root, 'contract.json');
    writeFileSync(contract, JSON.stringify({ paths }));
    const script = fileURLToPath(new URL('./check-openapi-coverage.mjs', import.meta.url));
    return spawnSync(process.execPath, [script, contract, root], { encoding: 'utf8' });
  };
  const complete = check();
  assert.equal(complete.status, 0, complete.stderr);

  delete paths['/calls'];
  delete paths['/calls/v2/{id}'];
  const missing = check();
  assert.equal(missing.status, 1);
  assert.match(missing.stderr, /PUT \/calls \(/);
  assert.match(missing.stderr, /GET \/calls\/v2\/\{id\} \(/);
  assert.doesNotMatch(missing.stderr, /application\//);
});
