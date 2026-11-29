# Testplan

This plan describes general software verification. Test results for individual
changes belong in their pull request and CI run.

## Unit and parser tests

- Exercise normal, missing, malformed, boundary, and unsupported input.
- Verify deterministic decoding and formatting.
- Verify that duplicate input does not create unintended duplicate records.
- Cover data migrations and backup/restore compatibility when those areas
  change.

## Android tests

- Test user-visible state transitions and empty/error states.
- Verify accessibility labels, large text, and narrow layouts for UI changes.
- Use an emulator or an explicitly assigned test device according to the
  applicable device-safety rules.

## Pull request checks

- Run targeted tests for the modified component.
- Ensure required automated checks and dependency checks are green before
  merge.
- FULL CI is required for release validation; see the
  [CI policy](../ci/FAST_FULL_POLICY.md).

Do not describe an unrun test as passed. Do not include private device data or
unredacted diagnostics in public test reports.
