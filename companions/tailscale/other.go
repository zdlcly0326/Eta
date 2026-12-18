//go:build !android

package main

// updateDefaultRouteInterface is a no-op off Android: desktop platforms
// discover the default route themselves, and the upstream cert LocalAPI
// handler is already registered there (registering it again would panic).
// This file exists so the companion also builds and can be smoke-tested
// on a development machine.
func updateDefaultRouteInterface(string) {}
