package flowdoc.plugin.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe

/**
 * LLM API Key 安全存储服务。
 *
 * 使用 IntelliJ PasswordSafe，底层集成操作系统密钥管理器：
 * - macOS：Keychain
 * - Windows：Credential Manager
 * - Linux：libsecret / KWallet（不可用时降级为加密文件）
 *
 * API Key **不会**写入 flowdoc.xml，不在 VCS 中泄漏。
 */
object LlmCredentialService {

    private const val SERVICE_NAME = "FlowDoc"

    private fun credentialAttributes(providerId: String): CredentialAttributes =
        CredentialAttributes(generateServiceName(SERVICE_NAME, "$providerId-api-key"))

    /**
     * 读取指定提供者的 API Key。
     * @param providerId 提供者标识，如 "openai"、"claude"
     * @return API Key 字符串，未设置时返回 null
     */
    fun getApiKey(providerId: String): String? =
        PasswordSafe.instance.getPassword(credentialAttributes(providerId))

    /**
     * 保存指定提供者的 API Key。
     * @param providerId 提供者标识
     * @param apiKey     API Key；传 null 或空字符串表示删除该凭据
     */
    fun setApiKey(providerId: String, apiKey: String?) {
        val creds = if (apiKey.isNullOrBlank()) null
                    else Credentials("flowdoc-$providerId", apiKey)
        PasswordSafe.instance.set(credentialAttributes(providerId), creds)
    }
}
