using System;
using System.IO;
using System.Runtime.InteropServices;
using Microsoft.Xna.Framework;

public static class SdlWindowCompat
{
    [DllImport("SDL2", CallingConvention = CallingConvention.Cdecl)]
    private static extern void SDL_RaiseWindow(IntPtr window);

    [DllImport("SDL2", CallingConvention = CallingConvention.Cdecl)]
    private static extern void SDL_SetWindowPosition(IntPtr window, int x, int y);

    [DllImport("SDL2", CallingConvention = CallingConvention.Cdecl)]
    private static extern int SDL_FlashWindow(IntPtr window, int operation);

    public static void SetUnicodeTitle(GameWindow window, string title) => window.Title = title;
    public static void StartFlashingIcon(GameWindow window) => SDL_FlashWindow(window.Handle, 2);
    public static void StopFlashingIcon(GameWindow window) => SDL_FlashWindow(window.Handle, 0);
    public static void Activate(GameWindow window) => SDL_RaiseWindow(window.Handle);
    public static bool IsSizeable(GameWindow window) => window.AllowUserResizing;
    public static void SetPosition(GameWindow window, int x, int y) => SDL_SetWindowPosition(window.Handle, x, y);
    public static Rectangle GetBounds(GameWindow window) => window.ClientBounds;

    // Windows FAudio opens streaming banks with the CRT's narrow file API.
    // The game runs from its own directory, so the built-in bank can use an ASCII relative path.
    public static string GetWaveBankPath(string path)
    {
        var workingDirectory = Environment.CurrentDirectory;
        var relative = Path.GetRelativePath(workingDirectory, path);
        if (Path.IsPathRooted(relative) || relative == ".." ||
            relative.StartsWith(".." + Path.DirectorySeparatorChar, StringComparison.Ordinal))
            return path;

        foreach (char character in relative)
        {
            if (character > 127)
                return path;
        }

        return relative;
    }
}
