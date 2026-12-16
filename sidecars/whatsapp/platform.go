package main

import "go.mau.fi/whatsmeow/proto/waCompanionReg"

// The phone lists linked devices by this platform and the OS name from store.SetOSInfo ("supermux").
func waCompanionPlatform() *waCompanionReg.DeviceProps_PlatformType {
	return waCompanionReg.DeviceProps_DESKTOP.Enum()
}
