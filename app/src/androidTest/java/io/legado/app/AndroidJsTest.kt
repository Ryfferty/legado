package io.legado.app

import cn.hutool.core.lang.JarClassLoader
import com.script.ScriptBindings
import com.script.ScriptException
import com.script.rhino.RhinoClassShutter
import com.script.rhino.RhinoScriptEngine
import dalvik.system.DexClassLoader
import org.intellij.lang.annotations.Language
import org.junit.Assert
import org.junit.Test
import org.htmlunit.corejs.javascript.DefiningClassLoader
import org.htmlunit.corejs.javascript.EcmaError
import java.net.URLClassLoader

class AndroidJsTest {

    @Test
    fun testPackages() {
        @Language("js")
        val js = """
            var accessKeyId = '1111';
            var accessKeySecret = '2222';
            var timestamp = '3333';
            var aly = new JavaImporter(Packages.javax.crypto.Mac, Packages.javax.crypto.spec.SecretKeySpec, Packages.javax.xml.bind.DatatypeConverter, Packages.java.net.URLEncoder, Packages.java.lang.String, Packages.android.util.Base64);
            with (aly) {
                function percentEncode(value) {
                    return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
                        .replace("*", "%2A").replace("%7E", "~")
                }
            
                function sign(stringToSign, accessKeySecret) {
                    var mac = Mac.getInstance('HmacSHA1');
                    mac.init(new SecretKeySpec(String(accessKeySecret + '&').getBytes("UTF-8"), "HmacSHA1"));
                    var signData = mac.doFinal(String(stringToSign).getBytes("UTF-8"));
                    var signBase64 = Base64.encodeToString(signData, Base64.NO_WRAP);
                    var signUrlEncode = percentEncode(signBase64);
                    return signUrlEncode;
                }
            }
            var query = 'AccessKeyId=' + accessKeyId + '&Action=CreateToken&Format=JSON&RegionId=cn-shanghai&SignatureMethod=HMAC-SHA1&SignatureNonce=' + "xxccrr" + '&SignatureVersion=1.0&Timestamp=' + percentEncode(timestamp) + '&Version=2019-02-28';
            var signStr = sign('GET&' + percentEncode('/') + '&' + percentEncode(query), accessKeySecret);
            var queryStringWithSign = "Signature=" + signStr + "&" + query;
            queryStringWithSign
        """.trimIndent()
        RhinoScriptEngine.eval(js)
        @Language("js")
        val js1 = """
            var returnData = new Packages.io.legado.app.api.ReturnData()
            returnData.getErrorMsg()
        """.trimIndent()
        val result1 = RhinoScriptEngine.eval(js1)
        Assert.assertEquals(result1, "未知错误,请联系开发者!")
    }

    @Test
    fun testPackages1() {
        URLClassLoader.getSystemClassLoader()
        DefiningClassLoader.getSystemClassLoader()
        JarClassLoader.getSystemClassLoader()
        DexClassLoader.getSystemClassLoader()
        @Language("js")
        val js = """
            var ji = new JavaImporter(Packages.org.htmlunit.corejs.javascript.DefiningClassLoader)
            with(ji) {
              let x = DefiningClassLoader.getSystemClassLoader()
            }
        """.trimIndent()
        // 安全预期：DefiningClassLoader 被 RhinoClassShutter 刻意封禁（见 RhinoClassShutter.kt:91），
        // 脚本访问必须被拒绝，且拒绝要可识别（ReferenceError 指向被拒类名），而不是让脚本拿到 ClassLoader。
        val exception = try {
            RhinoScriptEngine.eval(js)
            error("Rhino 沙箱应拒绝脚本访问 DefiningClassLoader，实际未被拦截")
        } catch (error: ScriptException) {
            error
        }
        val cause = exception.cause
        Assert.assertTrue(
            "期望 Rhino 以 EcmaError 拒绝脚本访问，实际原因: ${cause?.javaClass?.name}",
            cause is EcmaError
        )
        Assert.assertEquals("ReferenceError", (cause as EcmaError).name)
        Assert.assertTrue(
            "拒绝信息应指出被拒类名，实际信息: ${exception.message}",
            exception.message.orEmpty().contains("DefiningClassLoader")
        )
        // 封禁来自 RhinoClassShutter 的策略（类本身对 Java 代码可见，上面已直接调用），不是类缺失。
        Assert.assertFalse(
            RhinoClassShutter.visibleToScripts("org.htmlunit.corejs.javascript.DefiningClassLoader")
        )
        // 对照：未被封禁的 JDK 类仍可经脚本正常访问，说明拒绝仅针对受保护类。
        Assert.assertTrue(RhinoClassShutter.visibleToScripts("java.lang.String"))
        Assert.assertEquals("true", RhinoScriptEngine.eval("Packages.java.lang.String.valueOf(true)"))
    }

    @Test
    fun testMap() {
        val map = hashMapOf("id" to "3242532321")
        val bindings = ScriptBindings()
        bindings["result"] = map
        @Language("js")
        val jsMap = "$=result;id=$.id;id"
        val result = RhinoScriptEngine.eval(jsMap, bindings)
        Assert.assertEquals("3242532321", result)
        @Language("js")
        val jsMap1 = """result.get("id")"""
        val result1 = RhinoScriptEngine.eval(jsMap1, bindings)
        Assert.assertEquals("3242532321", result1)
    }

}