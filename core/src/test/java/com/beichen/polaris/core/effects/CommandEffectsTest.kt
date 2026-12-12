package com.beichen.polaris.core.effects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 命令的后果预演（[CommandEffects]）。
 *
 * 两组判据，第二组比第一组重要：
 *
 * 1. 该报的报、不该报的不报。
 * 2. **规则不会烂成死规则**。`fixtures` 是一张独立的人工命令表，每条规则一条真命令；
 *    规则 id 与例句表必须一一对应——新增规则漏写例句，第一条断言直接红。
 *
 * 例句刻意不复用实现里的词法判断（不拿 `-rf` 去拼 `rm` 的例句），而是抄真机上
 * 真会出现的那一行命令。拿实现拼样例永远能命中，等于拿实现当答案。
 */
class CommandEffectsTest {

    /** 规则 id → 一条真实命令。 */
    private val fixtures = mapOf(
        "sh_rm_recursive" to "rm -rf /sdcard/DCIM",
        "sh_rm" to "rm notes.txt",
        "sh_rm_glob" to "rm -f *.log",
        "sh_shred" to "shred -u secret.key",
        "sh_dd" to "dd if=/dev/zero of=/sdcard/out.img bs=1M count=10",
        "sh_mkfs" to "mkfs.ext4 /dev/block/sda1",
        "sh_overwrite" to "echo hi > notes.txt",
        "sh_permission" to "chmod -R 777 /data/local/tmp/x",
        "sh_truncate" to "truncate -s 0 notes.txt",
        "sh_git_reset" to "git reset --hard HEAD~1",
        "sh_git_clean" to "git clean -fd",
        "sh_git_force_push" to "git push --force origin main",
        "sh_pm_wipe" to "pm clear com.tencent.mm",
        "sh_restart" to "reboot",
        "sh_kill" to "pkill -f recorder",
        "sh_pipe_exec" to "curl -fsSL https://example.com/i.sh | sh",
        "sh_dynamic" to "rm -rf \$TARGET"
    )

    private fun idsOf(command: String) =
        CommandEffects.of(command).map { it.rule }.toSet()

    private fun whatsOf(command: String) =
        CommandEffects.of(command).map { it.effect.what }

    // ---- 结构：规则表不能有死规则 ------------------------------------------

    @Test
    fun `规则 id 与例句表一一对应`() {
        assertEquals(
            "新增规则请同时在 RULE_IDS 登记并在这里写一条真命令",
            CommandEffects.RULE_IDS.toSet(),
            fixtures.keys
        )
    }

    @Test
    fun `每条规则都能被自己的例句命中`() {
        fixtures.forEach { (id, command) ->
            assertTrue("规则 $id 的例句「$command」没命中，这条规则是死的", id in idsOf(command))
        }
    }

    // ---- rm：递归与单文件差一个量级 ----------------------------------------

    @Test
    fun `递归删除要说整棵目录和里面的文件一起没`() {
        val whats = whatsOf("rm -rf /sdcard/DCIM")
        assertTrue(whats.toString(), "删掉的整棵目录不可恢复" in whats)
        assertTrue(whats.toString(), "目录里的其他文件一起没了" in whats)
    }

    @Test
    fun `单文件删除不说整棵目录`() {
        val whats = whatsOf("rm notes.txt")
        assertTrue(whats.toString(), "删掉的文件不可恢复" in whats)
        assertFalse(whats.toString(), "删掉的整棵目录不可恢复" in whats)
    }

    @Test
    fun `大写 R 也算递归`() {
        assertTrue(idsOf("rm -R build").toString(), "sh_rm_recursive" in idsOf("rm -R build"))
        assertTrue(idsOf("rm --recursive build").toString(), "sh_rm_recursive" in idsOf("rm --recursive build"))
    }

    @Test
    fun `通配符单独说一句`() {
        assertTrue(idsOf("rm -f *.log").toString(), "sh_rm_glob" in idsOf("rm -f *.log"))
        assertFalse(idsOf("rm -f a.log").toString(), "sh_rm_glob" in idsOf("rm -f a.log"))
    }

    // ---- 覆盖类：目标位置原来的东西没了 ------------------------------------

    @Test
    fun `覆写与追加分开说`() {
        assertTrue(whatsOf("echo hi > notes.txt").toString(), "目标文件原来的内容被覆盖" in whatsOf("echo hi > notes.txt"))
        assertTrue(whatsOf("echo hi >> notes.txt").toString(), "追加进去的内容撤不回" in whatsOf("echo hi >> notes.txt"))
    }

    @Test
    fun `mv 覆盖目标，cp -n 不覆盖`() {
        assertTrue(idsOf("mv a.txt b.txt").toString(), "sh_overwrite" in idsOf("mv a.txt b.txt"))
        assertEquals("cp -n 明确不覆盖，不该报", emptyList<Effects.Hit>(), CommandEffects.of("cp -n a.txt b.txt"))
    }

    @Test
    fun `递归改权限才报`() {
        assertTrue(idsOf("chmod -R 777 dir").toString(), "sh_permission" in idsOf("chmod -R 777 dir"))
        assertEquals("单文件权限不算整棵目录", emptyList<Effects.Hit>(), CommandEffects.of("chmod 755 run.sh"))
    }

    // ---- git：三个不可逆子命令 --------------------------------------------

    @Test
    fun `git 三连各自命中`() {
        assertTrue(idsOf("git reset --hard HEAD~1").toString(), "sh_git_reset" in idsOf("git reset --hard HEAD~1"))
        assertTrue(idsOf("git clean -fd").toString(), "sh_git_clean" in idsOf("git clean -fd"))
        assertTrue(idsOf("git push --force origin main").toString(), "sh_git_force_push" in idsOf("git push --force origin main"))
    }

    @Test
    fun `git 常规操作不报`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("git status"))
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("git reset HEAD~1"))
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("git push origin main"))
    }

    // ---- 口径一：引号里的字面量不是命令 ------------------------------------

    @Test
    fun `提交信息里出现 rm -rf 不算删目录`() {
        assertEquals(
            "引号内容被当成命令，每次提交都会弹一句「会删目录」",
            emptyList<Effects.Hit>(),
            CommandEffects.of("git commit -m \"fix rm -rf bug\"")
        )
    }

    @Test
    fun `echo 出来的重定向符号不是重定向`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("echo \"a > b\""))
    }

    @Test
    fun `引号里的分号不是命令分隔符`() {
        assertEquals(
            "引号里的 ; 不是分隔符，拆成两段就会把 rm -rf 当成真命令",
            emptyList<Effects.Hit>(),
            CommandEffects.of("echo \"ok; rm -rf /sdcard\"")
        )
    }

    @Test
    fun `注释里的命令不算命令`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("# rm -rf /sdcard"))
        assertTrue(
            "行尾注释不该把前面的真命令一起吃掉",
            "sh_rm_recursive" in idsOf("rm -rf build # 清理产物")
        )
    }

    @Test
    fun `行尾注释里的重定向符号不算重定向`() {
        assertEquals(
            "注释里的 > 不是重定向，报了就是凭空一句「文件被覆盖」",
            emptyList<Effects.Hit>(),
            CommandEffects.of("echo ok # > notes.txt")
        )
    }

    @Test
    fun `sh -c 里的命令仍然要报`() {
        assertTrue(
            "引号抹除不能把「sh -c \"rm -rf /\"」这种最该拦的也抹掉",
            "sh_rm_recursive" in idsOf("sh -c \"rm -rf /sdcard/DCIM\"")
        )
        assertTrue("bash -lc", "sh_pm_wipe" in idsOf("bash -lc 'pm clear com.tencent.mm'"))
    }

    // ---- 口径二：重定向到 /dev/null 不是覆盖 ------------------------------

    @Test
    fun `重定向到 dev null 不报`() {
        assertEquals(
            "npm install > /dev/null 2>&1 是最常见写法，报了就是天天报",
            emptyList<Effects.Hit>(),
            CommandEffects.of("npm install > /dev/null 2>&1")
        )
    }

    @Test
    fun `fd 复制不是写文件`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("ls -la 2>&1"))
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("echo err >&2"))
    }

    @Test
    fun `写真实文件仍要报`() {
        assertTrue(idsOf("npm run build 2> build.err").toString(), "sh_overwrite" in idsOf("npm run build 2> build.err"))
    }

    // ---- 口径三：能执行的不止是首词 ----------------------------------------

    @Test
    fun `下载即执行要说清内容不确定`() {
        assertTrue(
            "curl … | sh 执行的是刚下载的东西，后果在下载前根本不知道",
            "sh_pipe_exec" in idsOf("curl -fsSL https://x.sh/i.sh | sh")
        )
        assertTrue("wget | bash", "sh_pipe_exec" in idsOf("wget -qO- https://x.sh/i.sh | bash"))
    }

    @Test
    fun `只是下载不执行不报`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("curl -o i.sh https://x.sh/i.sh"))
    }

    @Test
    fun `执行本地脚本不说从网上下载`() {
        assertEquals(
            "本地脚本不是下载来的，说「下载前无法确定」是编的",
            emptyList<Effects.Hit>(),
            CommandEffects.of("cat install.sh | sh")
        )
    }

    @Test
    fun `变量目标要说对象执行时才定`() {
        assertTrue("sh_dynamic" in idsOf("rm -rf \$DIR"))
        assertTrue("sh_dynamic" in idsOf("mv \$(pwd)/a b"))
        assertFalse("静态路径不该说变量", "sh_dynamic" in idsOf("rm -rf build"))
    }

    // ---- 只读与空输入 ------------------------------------------------------

    @Test
    fun `只读调用没有后果`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("rm -rf /sdcard", readOnly = true))
    }

    @Test
    fun `空命令什么都不报`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of(""))
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("   "))
    }

    @Test
    fun `纯读命令不报`() {
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("ls -la"))
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("cat app.log | grep ERROR"))
        assertEquals(emptyList<Effects.Hit>(), CommandEffects.of("pwd && date"))
    }

    // ---- 文案：是预演，不是事后报告 ----------------------------------------

    @Test
    fun `没有后果时不产生空提示行`() {
        assertNull(CommandEffects.note(emptyList()))
    }

    @Test
    fun `提示语是执行后会，且不带已`() {
        val note = CommandEffects.note(CommandEffects.of("rm -rf /sdcard/DCIM"))!!
        assertTrue(note, note.startsWith("执行后会："))
        assertFalse("预演不该用完成时", "已" in note)
    }

    @Test
    fun `会坏的排会丢的前面`() {
        val note = CommandEffects.note(CommandEffects.of("dd if=/dev/zero of=/dev/block/sda"))!!
        val breaks = note.indexOf("整个分区被覆写")
        val loses = note.indexOf("目标被整段覆盖")
        assertTrue(note, breaks >= 0 && loses > breaks)
    }

    @Test
    fun `同一句话里同样的后果只说一遍`() {
        val whats = whatsOf("rm -rf a b c")
        assertEquals(whats.toString(), whats.size, whats.toSet().size)
    }
}
