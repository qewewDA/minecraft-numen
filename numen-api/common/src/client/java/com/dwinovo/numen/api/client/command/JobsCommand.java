package com.dwinovo.numen.api.client.command;

import net.minecraft.client.resources.language.I18n;

/** 打开当前同伴的任务与进度，不向模型发送消息。 */
final class JobsCommand implements PageCommand {
    @Override public String name() { return "jobs"; }
    @Override public String description() { return I18n.get("numen.jobs.title"); }
    @Override public Page page() { return Page.JOBS; }
}
