// demo-device-profile 包正文（ES5，Rhino 沙箱）。
//
// deviceProfile 示范：manifest 只覆盖 packageName / filesDir 与两个系统属性，
// 未声明的 dataDir、ro.product.manufacturer、ro.product.brand、
// ro.build.version.release 由宿主注入真机值透传。probe 一次返回“覆盖值 +
// 透传值”，snapshot 返回 8 个闭合键的全量只读快照。
//
// 该段只影响本包自己的 __packApi.device 视图；不会改变宿主的 Build、其他包
// 或存量书源看到的值，也不是权限。
globalThis.__packExports = {
    probe: function (arg) {
        return {
            ok: true,
            overrides: {
                packageName: __packApi.device.get("packageName"),
                filesDir: __packApi.device.get("filesDir"),
                "ro.product.model": __packApi.device.get("ro.product.model"),
                "ro.build.version.sdk": __packApi.device.get("ro.build.version.sdk")
            },
            passthrough: {
                dataDir: __packApi.device.get("dataDir"),
                "ro.product.manufacturer": __packApi.device.get("ro.product.manufacturer"),
                "ro.product.brand": __packApi.device.get("ro.product.brand"),
                "ro.build.version.release": __packApi.device.get("ro.build.version.release")
            }
        };
    },

    snapshot: function (arg) {
        // 无参 device.get() 返回每次新建的 sealed 快照，键固定为 8 个闭合名。
        return { ok: true, values: __packApi.device.get() };
    }
};