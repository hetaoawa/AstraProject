package top.hetaoawa.astra.qq;

/** Operation IDs generated from the verified official protocol catalog. */
public final class QqEndpoints {
  private QqEndpoints() {}

  public static final String CHANNELS_CHANNEL_ID_DELETE = "channels_channel_id.delete";
  public static final String CHANNELS_CHANNEL_ID_GET = "channels_channel_id.get";
  public static final String CHANNELS_CHANNEL_ID_PATCH = "channels_channel_id.patch";
  public static final String GATEWAY_GET = "gateway.get";
  public static final String GUILDS_GUILD_ID_CHANNELS_GET = "guilds_guild_id_channels.get";
  public static final String GUILDS_GUILD_ID_GET = "guilds_guild_id.get";
  public static final String USERS_ME_GET = "users_me.get";
  public static final String INTERACTIONS_INTERACTION_ID_PUT = "interactions_interaction_id.put";
  public static final String USERS_ME_GUILDS_GET = "users_me_guilds.get";
  public static final String V2_GENERATE_URL_LINK_POST = "v2_generate_url_link.post";
  public static final String GUILDS_GUILD_ID_CHANNELS_POST = "guilds_guild_id_channels.post";
  public static final String V2_GROUPS_GROUP_ID_UPLOAD_PART_FINISH_POST =
      "v2_groups_group_id_upload_part_finish.post";
  public static final String V2_GROUPS_GROUP_ID_UPLOAD_PREPARE_POST =
      "v2_groups_group_id_upload_prepare.post";
  public static final String V2_GROUPS_GROUP_OPENID_APPROVAL_JOIN_REQUEST_MEMBER_OPENID_POST =
      "v2_groups_group_openid_approval_join_request_member_openid.post";
  public static final String V2_GROUPS_GROUP_OPENID_BATCH_REMOVE_MEMBERS_POST =
      "v2_groups_group_openid_batch_remove_members.post";
  public static final String V2_GROUPS_GROUP_OPENID_BOT_STATE_GET =
      "v2_groups_group_openid_bot_state.get";
  public static final String V2_GROUPS_GROUP_OPENID_FILES_POST =
      "v2_groups_group_openid_files.post";
  public static final String V2_GROUPS_GROUP_OPENID_ANNOUNCES_GET =
      "v2_groups_group_openid_announces.get";
  public static final String V2_GROUPS_GROUP_OPENID_INFO_GET = "v2_groups_group_openid_info.get";
  public static final String V2_GROUPS_GROUP_OPENID_JOIN_REQUEST_LIST_GET =
      "v2_groups_group_openid_join_request_list.get";
  public static final String V2_GROUPS_GROUP_OPENID_MEMBER_BLACKLIST_POST =
      "v2_groups_group_openid_member_blacklist.post";
  public static final String V2_GROUPS_GROUP_OPENID_MEMBER_BLACKLIST_GET =
      "v2_groups_group_openid_member_blacklist.get";
  public static final String V2_GROUPS_GROUP_OPENID_MEMBERS_GET =
      "v2_groups_group_openid_members.get";
  public static final String V2_GROUPS_GROUP_OPENID_MESSAGES_POST =
      "v2_groups_group_openid_messages.post";
  public static final String V2_GROUPS_GROUP_OPENID_MEMBERS_MEMBER_OPENID_GET =
      "v2_groups_group_openid_members_member_openid.get";
  public static final String V2_GROUPS_GROUP_OPENID_MESSAGES_MESSAGE_ID_DELETE =
      "v2_groups_group_openid_messages_message_id.delete";
  public static final String V2_GROUPS_GROUP_OPENID_RESTRICT_CHAT_SETTING_POST =
      "v2_groups_group_openid_restrict_chat_setting.post";
  public static final String V2_GROUPS_JOIN_APPROVAL_STRATEGY_GET =
      "v2_groups_join_approval_strategy.get";
  public static final String V2_GROUPS_JOIN_APPROVAL_STRATEGY_POST =
      "v2_groups_join_approval_strategy.post";
  public static final String V2_GROUPS_GROUP_OPENID_RESTRICT_CHAT_SETTING_GET =
      "v2_groups_group_openid_restrict_chat_setting.get";
  public static final String V2_GROUPS_JOIN_APPROVAL_STRATEGY_STRATEGY_ID_DELETE =
      "v2_groups_join_approval_strategy_strategy_id.delete";
  public static final String V2_GROUPS_JOIN_APPROVAL_STRATEGY_STRATEGY_ID_PATCH =
      "v2_groups_join_approval_strategy_strategy_id.patch";
  public static final String V2_GROUPS_JOIN_APPROVAL_STRATEGY_STRATEGY_ID_EXECUTE_POST =
      "v2_groups_join_approval_strategy_strategy_id_execute.post";
  public static final String V2_GROUPS_JOIN_APPROVAL_STRATEGY_STRATEGY_ID_WHITELIST_USERS_POST =
      "v2_groups_join_approval_strategy_strategy_id_whitelist_users.post";
  public static final String V2_MENU_GET = "v2_menu.get";
  public static final String V2_MENU_PUT = "v2_menu.put";
  public static final String V2_PANELS_GET = "v2_panels.get";
  public static final String V2_PANELS_PANEL_ID_DELETE = "v2_panels_panel_id.delete";
  public static final String V2_PANELS_PANEL_ID_GET = "v2_panels_panel_id.get";
  public static final String V2_PANELS_POST = "v2_panels.post";
  public static final String V2_USERS_USER_ID_UPLOAD_PREPARE_POST =
      "v2_users_user_id_upload_prepare.post";
  public static final String V2_PANELS_PANEL_ID_PUT = "v2_panels_panel_id.put";
  public static final String V2_USERS_USER_ID_UPLOAD_PART_FINISH_POST =
      "v2_users_user_id_upload_part_finish.post";
  public static final String V2_USERS_USER_OPENID_FILES_POST = "v2_users_user_openid_files.post";
  public static final String V2_PANELS_PANEL_ID_TARGET_PUT = "v2_panels_panel_id_target.put";
  public static final String V2_USERS_USER_OPENID_MESSAGES_MESSAGE_ID_DELETE =
      "v2_users_user_openid_messages_message_id.delete";
  public static final String V2_USERS_USER_OPENID_MESSAGES_POST =
      "v2_users_user_openid_messages.post";
  public static final String V2_USERS_USER_OPENID_STREAM_MESSAGES_POST =
      "v2_users_user_openid_stream_messages.post";
  public static final String GET_GUILD_API_PERMISSION = "get_guild_api_permission";
  /** @deprecated 频道公告接口【已下线】。 */
  @Deprecated
  public static final String DELETE_GUILD_ANNOUNCES = "delete_guild_announces";
  public static final String POST_API_PERMISSION_DEMAND = "post_api_permission_demand";
  public static final String AUDIO_CONTROL = "audio_control";
  public static final String DELETE_MIC = "delete_mic";
  public static final String DELETE_THREAD = "delete_thread";
  /** @deprecated 频道公告接口【已下线】。 */
  @Deprecated
  public static final String POST_GUILD_ANNOUNCES = "post_guild_announces";
  public static final String PUT_MIC = "put_mic";
  public static final String GET_THREADS_LIST = "get_threads_list";
  public static final String GET_THREAD = "get_thread";
  public static final String PUT_THREAD = "put_thread";
  public static final String GET_PINS_MESSAGE = "get_pins_message";
  public static final String DELETE_PINS_MESSAGE = "delete_pins_message";
  public static final String DELETE_SCHEDULE = "delete_schedule";
  public static final String PUT_PINS_MESSAGE = "put_pins_message";
  public static final String GET_SCHEDULE = "get_schedule";
  public static final String GET_SCHEDULES = "get_schedules";
  public static final String PATCH_SCHEDULE = "patch_schedule";
  public static final String POST_SCHEDULE = "post_schedule";
  public static final String DMS_DELETE_DMS_GUILD_ID_MESSAGES_MESSAGE_ID =
      "dms.delete.dms_guild_id_messages_message_id";
  public static final String DMS_POST_DMS_GUILD_ID_MESSAGES = "dms.post.dms_guild_id_messages";
  public static final String RECALL = "recall";
  public static final String SEND = "send";
  public static final String GET_CHANNEL_ROLES_PERMISSIONS = "get_channel_roles_permissions";
  public static final String GET_CHANNEL_PERMISSIONS = "get_channel_permissions";
  public static final String PUT_CHANNEL_ROLES_PERMISSIONS = "put_channel_roles_permissions";
  public static final String PUT_CHANNEL_PERMISSIONS = "put_channel_permissions";
  public static final String GET_GUILD_ROLES = "get_guild_roles";
  public static final String DELETE_GUILD_MEMBER_ROLE = "delete_guild_member_role";
  public static final String POST_GUILD_ROLE = "post_guild_role";
  public static final String DELETE_GUILD_ROLE = "delete_guild_role";
  public static final String PATCH_GUILD_ROLE = "patch_guild_role";
  public static final String PUT_GUILD_MEMBER_ROLE = "put_guild_member_role";
  public static final String GET_ONLINE_NUMS = "get_online_nums";
  public static final String GET_MEMBER = "get_member";
  public static final String GET_MEMBERS = "get_members";
  public static final String DELETE_MEMBER = "delete_member";
  public static final String GET_ROLE_MEMBERS = "get_role_members";
  public static final String PATCH_GUILD_MEMBER_MUTE = "patch_guild_member_mute";
  public static final String PATCH_GUILD_MUTE_MULTI_MEMBER = "patch_guild_mute_multi_member";
  public static final String MESSAGE_SETTING = "message_setting";
  public static final String PATCH_GUILD_MUTE = "patch_guild_mute";
  public static final String GATEWAY_BOT_GET = "gateway_bot.get";
  public static final String CHANNEL_REACTIONS_PUT = "channel_reactions.put";
  public static final String CHANNEL_REACTIONS_DELETE = "channel_reactions.delete";
  public static final String CHANNEL_REACTIONS_GET = "channel_reactions.get";
  public static final String V2_MEDIA_IMAGES_PREPARE_POST = "v2_media_images_prepare.post";
  public static final String V2_MEDIA_IMAGES_COMPLETE_POST = "v2_media_images_complete.post";
  public static final String V2_MEDIA_IMAGES_GET = "v2_media_images.get";
  public static final String V2_USERS_USER_OPENID_INFO_GET = "v2_users_user_openid_info.get";
  public static final String V2_MEDIA_IMAGES_IMAGE_ID_DELETE_DELETE =
      "v2_media_images_image_id_delete.delete";
}
