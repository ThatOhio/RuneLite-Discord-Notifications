package com.discordnotifications.notifiers;

import com.discordnotifications.BossNames;
import com.discordnotifications.DiscordNotificationsConfig;
import com.discordnotifications.DiscordWebhookService;
import com.discordnotifications.KillCountService;
import com.discordnotifications.Notification;
import java.util.EnumSet;
import net.runelite.api.Client;
import net.runelite.api.Player;
import net.runelite.api.WorldType;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.widgets.Widget;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(MockitoJUnitRunner.class)
public class KillCountNotifierPartyTest
{
	@Mock
	private Client client;

	@Mock
	private DiscordNotificationsConfig config;

	@Mock
	private DiscordWebhookService webhookService;

	@Mock
	private HeldNotifications heldNotifications;

	@Mock
	private KillCountService killCountService;

	@Mock
	private Player player;

	@InjectMocks
	private KillCountNotifier notifier;

	@Before
	public void setUp()
	{
		lenient().when(client.getWorldType()).thenReturn(EnumSet.noneOf(WorldType.class));
		lenient().when(client.getLocalPlayer()).thenReturn(player);
		lenient().when(player.getName()).thenReturn("Bob");
		lenient().when(config.includeKillCounts()).thenReturn(true);
		lenient().when(config.notifyPersonalBests()).thenReturn(true);
		lenient().when(config.personalBestMessage()).thenReturn("$name has just set a new personal best at $boss$kc$time$party");
	}

	private void chat(String message)
	{
		notifier.onGameMessage(message, BossNames.parseBoss(message));
	}

	private String posted()
	{
		notifier.onGameTick();
		ArgumentCaptor<Notification> sent = ArgumentCaptor.forClass(Notification.class);
		verify(webhookService).send(sent.capture());
		return sent.getValue().getText();
	}

	@Test
	public void fracturedArchiveBestHasTeamSize()
	{
		when(client.getVarcStrValue(VarClientID.TFA_CLIENT_NAME0)).thenReturn("Bob");
		when(client.getVarcStrValue(VarClientID.TFA_CLIENT_NAME0 + 1)).thenReturn("Kidney Letics");

		chat("The Fractured Archive: Total completion time: 20:12.00 (new personal best)");
		chat("Your completed Fractured Archive count is: 428.");

		assertEquals("Bob has just set a new personal best at Fractured Archive (KC 428) in 20:12.00 (team of 2)", posted());
	}

	@Test
	public void coxReadsTheSidePanel()
	{
		Widget list = mock(Widget.class);
		Widget[] rows = {mock(Widget.class), mock(Widget.class), mock(Widget.class)};
		when(rows[0].getName()).thenReturn("<col=ffffff>Bob</col>");
		when(rows[1].getName()).thenReturn("");
		when(rows[2].getName()).thenReturn("<col=ffffff>Zezima</col>");
		when(list.getChildren()).thenReturn(rows);
		when(client.getWidget(InterfaceID.RaidsSidepanel.LIST)).thenReturn(list);

		notifier.onFriendsChatNotification("Congratulations - your raid is complete! Team size: 2 players Duration: 25:00.00 (new personal best)");
		chat("Your completed Chambers of Xeric count is: 50.");

		assertEquals("Bob has just set a new personal best at Chambers of Xeric (KC 50) in 25:00.00 (team of 2)", posted());
	}

	@Test
	public void bossOutsideRaidsHasNoParty()
	{
		lenient().when(client.getVarcStrValue(VarClientID.TFA_CLIENT_NAME0)).thenReturn("Bob");

		chat("Fight duration: 0:56.50 (new personal best).");
		chat("Your Zulrah kill count is: 12.");

		assertEquals("Bob has just set a new personal best at Zulrah (KC 12) in 0:56.50", posted());
	}
}
