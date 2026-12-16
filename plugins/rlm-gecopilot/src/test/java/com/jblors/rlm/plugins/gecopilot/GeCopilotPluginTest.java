package com.jblors.rlm.plugins.gecopilot;

import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;

public class GeCopilotPluginTest
{
    public static void main(String[] args) throws Exception
    {
        ExternalPluginManager.loadBuiltin(GeCopilotPlugin.class);
        RuneLite.main(args);
    }
}
