# Model repositories

`:core:data` stores hosts, workspace layout, and app preferences in separate
DataStore files. Both workspace repositories share the collection migration.
When an older layout contains preferences, DataStore commits the preferences
before it replaces the layout. A retry uses the committed preferences.
Unreadable files and unsupported versions surface as read failures.

From the repository root, run `scripts/dev/test.py CollectionRepositoryTest
HostRepositoryTest HostCatalogCodecGoldenTest`.
