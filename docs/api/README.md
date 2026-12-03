# API contract governance

`openapi.yaml` is the browser-facing contract baseline for the platform API.

Every public endpoint change must update the contract in the same change. CI
validates the document with Redocly. Removing a field, changing a field type,
making an optional field required, or removing an endpoint is a breaking change
and requires an explicit API version or migration note before release.

The contract covers every public route. New endpoints must be added before they
are exposed to the web client, and their successful responses must declare the
concrete `data` model used for client generation.

CI also scans all production `@RestController` mappings and fails when a route
is not present in the bundled OpenAPI document. Successful JSON responses must
reference endpoint-specific response models; direct use of an untyped
`ApiResponse` is rejected so generated clients never degrade to `data: any`.

Authenticated operations must declare their possible `401` and `403`
responses. Resource and state-transition operations should declare `404` and
`409` when applicable. These responses use the same stable envelope and error
codes as `GlobalExceptionHandler`; adding a new error code requires updating
`ErrorCode`, this contract, and compatibility tests together.


## Run memory v2 additive detail fields

Run detail `graphTrace.steps` can include `HISTORY_SEARCH`, `PAGE_READ`, and
`MEMORY_DELIVERY`. Their detail JSON records source digests/ranges, omitted
sources, frozen budgets and assembly status. `ASSEMBLED_DELIVERY_UNKNOWN` means
only the immutable assembly record exists; `RESPONSE_STORED` is not semantic
coverage. Existing clients must continue to render unknown step/status codes.
Knowledge retrieval tool results may include optional `provenance` with original
seed ranks and delivered UTF-16 ranges; it is not a replacement for citations or
authorization. Policy1 and prior results without provenance remain readable.
These internal operations do not add public endpoints. See
[deployment and protocol examples](../operations/run-memory-v2.md).
