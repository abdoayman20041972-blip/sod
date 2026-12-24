package com.yugahashimoto.andcode.ui.navigation

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.feature.room.RoomListScreen
import com.yugahashimoto.andcode.feature.room.RoomScreen
import com.yugahashimoto.andcode.feature.room.RoomViewModel

/** Phase 5b room destinations: list (drawer root) and one room. */
fun NavGraphBuilder.roomNavGraph(
    navController: NavHostController,
    roomViewModel: RoomViewModel,
    onOpenDrawer: () -> Unit,
) {
    composable(ROUTE_ROOMS) {
        RoomListScreen(
            viewModel = roomViewModel,
            onOpenDrawer = onOpenDrawer,
            onOpenRoom = { roomId ->
                navController.navigate(roomDetailRoute(roomId)) { launchSingleTop = true }
            },
        )
    }

    composable(
        route = ROOM_DETAIL_ROUTE_PATTERN,
        arguments = listOf(navArgument("roomId") { type = NavType.StringType }),
    ) { backStackEntry ->
        val roomId = decodeRouteArg(backStackEntry.arguments?.getString("roomId").orEmpty())
        // Null until the list first loads, so a deep link to a deleted room
        // (loaded, absent) drops to the list instead of a blank screen, while
        // a still-loading list waits.
        val rooms: List<RoomEntity>? by roomViewModel.rooms.collectAsState(initial = null)
        val room = rooms?.firstOrNull { it.id == roomId }
        if (room == null) {
            LaunchedEffect(rooms) {
                if (rooms != null) navController.popBackStack()
            }
        } else {
            RoomScreen(
                room = room,
                viewModel = roomViewModel,
                onBack = { navController.popBackStack() },
            )
        }
    }
}
