# Host management

`:feature:hosts` owns the host editor and device suggestions. It uses the
connection ports, model, discovery contract, repositories, key vault, secrets,
and shared UI. App composition supplies the host editor's SSH key picker.

From the repository root, run `scripts/dev/test.py HostsScreenTest
HostsViewModelTest HostsViewModelConcurrencyTest HostPasswordEditorTest`.
