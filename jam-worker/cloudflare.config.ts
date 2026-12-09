import { bindings, defineConfig, exports } from "cf/config";

export default defineConfig({
	worker: {
		name: "asuka-mujica-jam",
		compatibilityDate: "2026-01-01",
		entrypoint: "src/index.mjs",
		domains: [
			"jam.asuka-mujica.rei.ci",
		],
		env: {
			STUN_URLS: bindings.text("stun:stun.chat.bilibili.com:3478,stun:stun.hitv.com:3478,stun:stun.cloudflare.com:3478"),
			TURN_TTL_SECONDS: bindings.text("600"),
			JAM_SLOTS: bindings.durableObject({
				worker: "asuka-mujica-jam",
				exportName: "JamRoomSlot",
			}),
		},
		exports: {
			JamRoomSlot: exports.durableObject({
				storage: "sqlite",
			}),
		},
	},
});
