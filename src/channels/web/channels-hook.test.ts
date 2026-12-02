import { expect, test } from "bun:test"
import { channelsHookUrl, matchChannelsHook } from "./channels-hook"

test("matches /channels/hooks/<service>/<a_ id> and nothing looser", () => {
  expect(matchChannelsHook("/channels/hooks/whatsapp_business/a_7f2k")).toEqual({ service: "whatsapp_business", account: "a_7f2k" })
  expect(matchChannelsHook("/channels/hooks/telegram/a_1/")).toEqual({ service: "telegram", account: "a_1" })
  for (const bad of ["/channels/hooks/whatsapp_business", "/channels/hooks/WA/a_1", "/channels/hooks/x/b_1", "/channels/hooks/x/a_1/extra", "/channels/hooks/../a_1", "/channels/accounts"]) {
    expect(matchChannelsHook(bad)).toBeUndefined()
  }
})

test("channelsHookUrl joins the public origin without a double slash", () => {
  expect(channelsHookUrl("https://h-abc.relay.supermux.dev/", "whatsapp_business", "a_1")).toBe("https://h-abc.relay.supermux.dev/channels/hooks/whatsapp_business/a_1")
})
