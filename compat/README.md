# Compatibility with 0.1.0

`run-v0.1.0.sh` checks that code written for LangBraid 0.1.0 still works. It takes the 0.1.0 examples and test suite from the `0.1.0` tag and builds them, unchanged, against the libraries of this checkout:

```sh
mvn install -DskipTests
sh compat/run-v0.1.0.sh
```

One 0.1.0 test is left out, because v0.2.0 changed what it checks on purpose. `ApprovalTest#checksApprovalSettings` expected that an agent that needs approval can't be used as a tool. Since v0.2.0 it can be one, and its pause pauses the calling run.

Two other checks run with the usual build:

- `StoredRunsFromV010Test` loads journals that the 0.1.0 release wrote, and exports, resumes and continues them: a finished run, one paused for approval, one stopped during a tool, one stopped during a model call, and one that called another agent.
- Every run record and run graph that the tests export, and every valid example in `spec/examples`, events included, is checked against the schemas 0.1.0 published, in `spec/compat/v0.1.0`.
