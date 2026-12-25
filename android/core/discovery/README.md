# Tailscale API discovery

`:core:discovery` requests devices from the Tailscale API, validates the
response, and prepares device suggestions for the host editor. It uses the saved
host model and Kotlin libraries for coroutines and JSON.

From the repository root, run `scripts/dev/test.py TailscaleDiscoveryAdapterTest
TailscaleDiscoveryTest`.
