/*
 * Copyright (c) 2002-2021, City of Paris
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 *  1. Redistributions of source code must retain the above copyright notice
 *     and the following disclaimer.
 *
 *  2. Redistributions in binary form must reproduce the above copyright notice
 *     and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 *  3. Neither the name of 'Mairie de Paris' nor 'Lutece' nor the names of its
 *     contributors may be used to endorse or promote products derived from
 *     this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * License 1.0
 */
package fr.paris.lutece.plugins.elasticdata.modules.appointment.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import fr.paris.lutece.plugins.elasticdata.business.IndexerAction;
import fr.paris.lutece.plugins.elasticdata.business.IndexerActionHome;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;

/**
 * The updates of the indexes that are not done yet, kept in the queue of plugin-elasticdata (table elasticdata_indexer_action) under a data source id of their
 * own : the incremental daemon of plugin-elasticdata, which expects one document by resource, does not read them. An update is recorded before the call to
 * Elasticsearch and removed once it succeeded, {@link AppointmentIndexReplayDaemon} does again the ones that stay.
 *
 * A new request on the same resource replaces the action by one with another id. An indexing reads the id of the action before it reads the data, and only
 * removes this id : a request received meanwhile stays in the queue.
 *
 * For an appointment, this id is also the version of the update, shared by all the instances. An indexing whose action was replaced or removed before its end
 * may have written older data after another instance wrote newer ones : its update is recorded again, and done again from the current data.
 *
 * It is the same for the reindexing of the slots of a form, whole or between two dates : a new request on the form gives a new id to its other reindexings. A
 * reservation does not, a form often reserved would be indexed without end : the slot is written, and its action stays in the queue until no reindexing of its
 * form, which may have read the slot before the reservation, is pending any more. The slot alone is then written again.
 */
public final class PendingIndexActions
{
    static final String ID_DATASOURCE = "elasticdata-appointment.pending";
    public static final String SLOT = "slot";
    public static final String FORM = "form";
    public static final String RANGE = "range";
    public static final String APPOINTMENT = "appointment";
    public static final String HISTORY = "history";
    private static final String SEPARATOR = ":";
    private static final int RECORD_ATTEMPTS = 3;
    private static final Logger LOGGER = LogManager.getLogger( );
    private static final RepeatedErrorLog REPEATED_ERRORS = new RepeatedErrorLog( LOGGER );
    private static final String KEY_QUEUE = "appointment.elastic.queue";
    private static final String KEY_UPDATE = "appointment.elastic.update";

    /** The queue (replaced by a test double in the unit tests) */
    static Queue _queue = new DatabaseQueue( );

    /** The queue of the actions */
    interface Queue
    {
        /**
         * @param strKey
         *            the key of a resource
         * @return the action of this resource, null if none
         */
        IndexerAction find( String strKey );

        /**
         * @param strKey
         *            the key of a resource
         * @return false if this resource already has an action
         */
        boolean add( String strKey );

        /**
         * @param nIdAction
         *            the id of the action to remove
         */
        void remove( int nIdAction );

        /** @return all the actions, the oldest first */
        List<IndexerAction> list( );
    }

    /** The table of plugin-elasticdata */
    private static final class DatabaseQueue implements Queue
    {
        @Override
        public IndexerAction find( String strKey )
        {
            return IndexerActionHome.findByIdResource( strKey, ID_DATASOURCE );
        }

        @Override
        public boolean add( String strKey )
        {
            IndexerAction action = new IndexerAction( );
            action.setIdResource( strKey );
            action.setIdDataSource( ID_DATASOURCE );
            action.setIdTask( IndexerAction.TASK_MODIFY );
            return IndexerActionHome.createIfAbsent( action );
        }

        @Override
        public void remove( int nIdAction )
        {
            IndexerActionHome.remove( nIdAction );
        }

        @Override
        public List<IndexerAction> list( )
        {
            return IndexerActionHome.getIndexerActionsList( ID_DATASOURCE );
        }
    }

    /** Private constructor */
    private PendingIndexActions( )
    {
    }

    /**
     * Builds the key of a resource
     *
     * @param strType
     *            the type
     * @param parts
     *            the id, and the dates of a range
     * @return the key
     */
    public static String key( String strType, Object... parts )
    {
        StringBuilder sb = new StringBuilder( strType );
        for ( Object part : parts )
        {
            sb.append( SEPARATOR ).append( part );
        }
        return sb.toString( );
    }

    /**
     * Splits a key built by {@link #key(String, Object...)}
     *
     * @param strKey
     *            the key
     * @return the type and its parts
     */
    static String [ ] split( String strKey )
    {
        return strKey.split( SEPARATOR );
    }

    /**
     * Records updates, then does them. During an outage they are only recorded : each call would wait for its timeout. An error does not reach the caller,
     * which may be the action of a user : the updates stay in the queue.
     *
     * @param indexing
     *            what does the updates
     * @param keys
     *            the keys of the resources
     */
    public static void recordAndIndex( Runnable indexing, String... keys )
    {
        for ( String strKey : keys )
        {
            record( strKey );
        }
        index( indexing, keys );
    }

    /**
     * Does updates already recorded, unless an outage was noticed a moment ago. An error does not reach the caller, the updates stay in the queue.
     *
     * @param indexing
     *            what does the updates
     * @param keys
     *            the keys of the resources
     */
    public static void index( Runnable indexing, String... keys )
    {
        if ( !AppointmentIndexLog.isPaused( ) )
        {
            try
            {
                indexing.run( );
            }
            catch( RuntimeException e )
            {
                LOGGER.debug( "The update {} of the index failed", ( ) -> String.join( ", ", keys ), ( ) -> e );
                REPEATED_ERRORS.errorWithoutException( KEY_UPDATE, "The update " + String.join( ", ", keys ) + " of the appointment indexes failed ("
                        + RepeatedErrorLog.describe( e ) + "), it stays in the queue and is tried again", e );
            }
        }
    }

    /**
     * Records an update before it is done. The indexing goes on when the queue cannot be written : it is then as if the queue did not exist.
     *
     * @param strKey
     *            the key of the resource
     */
    public static void record( String strKey )
    {
        try
        {
            renewRelated( strKey );
            replace( strKey );
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
        }
    }

    /**
     * Gives a new action to a resource
     *
     * @param strKey
     *            the key of the resource
     */
    private static void replace( String strKey )
    {
        for ( int i = 0; i < RECORD_ATTEMPTS; i++ )
        {
            IndexerAction action = _queue.find( strKey );
            if ( action != null )
            {
                _queue.remove( action.getId( ) );
            }
            if ( _queue.add( strKey ) )
            {
                REPEATED_ERRORS.end( KEY_QUEUE );
                return;
            }
            // another request on the same resource was recorded at the same time, maybe already read by its indexing
        }
        if ( _queue.find( strKey ) == null )
        {
            REPEATED_ERRORS.errorWithoutException( KEY_QUEUE, "The update " + strKey
                    + " of the appointment indexes is not in the queue: it is not tried again if it fails" );
            return;
        }
        LOGGER.debug( "The update {} is already in the queue", strKey );
    }

    /**
     * The updates of an appointment and of its history write the same document : a request on one of them gives a new id to the action of the other, so that an
     * indexing in progress sees that its data may be old. It is the same for the reindexings of a form.
     *
     * @param strKey
     *            the key of the resource
     */
    private static void renewRelated( String strKey )
    {
        String [ ] parts = split( strKey );
        if ( APPOINTMENT.equals( parts [0] ) || HISTORY.equals( parts [0] ) )
        {
            String strRelated = key( APPOINTMENT.equals( parts [0] ) ? HISTORY : APPOINTMENT, parts [1] );
            IndexerAction related = _queue.find( strRelated );
            if ( related != null )
            {
                _queue.remove( related.getId( ) );
                _queue.add( strRelated );
            }
        }
        else
            if ( FORM.equals( parts [0] ) || RANGE.equals( parts [0] ) )
            {
                for ( IndexerAction related : _queue.list( ) )
                {
                    if ( !strKey.equals( related.getIdResource( ) ) && isReindexing( related, parts [1] ) )
                    {
                        _queue.remove( related.getId( ) );
                        _queue.add( related.getIdResource( ) );
                    }
                }
            }
    }

    /**
     * @param action
     *            an action
     * @param idForm
     *            the id of a form
     * @return whether the action indexes again the slots of this form, all of them or those of a range
     */
    private static boolean isReindexing( IndexerAction action, Object idForm )
    {
        // with the separator : the form 1 is not the form 12
        return action.getIdResource( ).equals( key( FORM, idForm ) ) || action.getIdResource( ).startsWith( key( RANGE, idForm ) + SEPARATOR );
    }

    /**
     * Reads the actions of appointments that an indexing will do, see {@link #beginVersions(Collection)}
     *
     * @param strType
     *            {@link #APPOINTMENT} or {@link #HISTORY}
     * @param listIdAppointment
     *            the ids of the appointments
     * @return the id of the action of each key, for {@link #doneVersions(Map)}
     */
    static Map<String, Integer> beginVersions( String strType, Collection<Integer> listIdAppointment )
    {
        List<String> listKeys = new ArrayList<>( );
        listIdAppointment.forEach( nIdAppointment -> listKeys.add( key( strType, nIdAppointment ) ) );
        return beginVersions( listKeys );
    }

    /**
     * Reads the actions that an indexing will do, and creates the ones already removed by another indexing : without an id, the end of this indexing could not
     * know that its data are old. To be called before the data are read.
     *
     * @param listKeys
     *            the keys of the resources
     * @return the id of the action of each key, for {@link #doneVersions(Map)} or {@link #doneReindexing(Map)}
     */
    static Map<String, Integer> beginVersions( Collection<String> listKeys )
    {
        Map<String, Integer> mapVersions = new LinkedHashMap<>( );
        try
        {
            for ( String strKey : listKeys )
            {
                IndexerAction action = _queue.find( strKey );
                if ( action == null )
                {
                    _queue.add( strKey );
                    action = _queue.find( strKey );
                }
                if ( action != null )
                {
                    mapVersions.put( strKey, action.getId( ) );
                }
            }
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
        }
        return mapVersions;
    }

    /**
     * Ends an indexing of appointments that succeeded : removes its actions, and records again the updates whose action is no longer the one read at the
     * beginning
     *
     * @param mapVersions
     *            the ids given by {@link #beginVersions(String, Collection)}
     */
    static void doneVersions( Map<String, Integer> mapVersions )
    {
        if ( endVersions( mapVersions ) && !AppointmentIndexReplayService.isReplaying( ) )
        {
            // the daemon does not wake itself up : two instances could go on replacing the actions of each other
            AppointmentIndexLog._wakeUp.run( );
        }
    }

    /**
     * Ends a reindexing of the slots of a form that succeeded, as {@link #doneVersions(Map)} does. The slots written meanwhile are still in the queue.
     *
     * @param mapVersions
     *            the ids given by {@link #beginVersions(Collection)}
     * @return whether the caller must wake up the daemon, once it has released its lock. The daemon may then wake itself up : each time, a reindexing has left
     *         the queue.
     */
    static boolean doneReindexing( Map<String, Integer> mapVersions )
    {
        if ( endVersions( mapVersions ) )
        {
            return !AppointmentIndexReplayService.isReplaying( );
        }
        try
        {
            return _queue.list( ).stream( ).anyMatch( action -> action.getIdResource( ).startsWith( SLOT + SEPARATOR ) );
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
            return false;
        }
    }

    /**
     * Removes the actions of an indexing that succeeded, and records again the updates whose action is no longer the one read at the beginning
     *
     * @param mapVersions
     *            the ids of the actions
     * @return true if an update is recorded again
     */
    private static boolean endVersions( Map<String, Integer> mapVersions )
    {
        boolean bCrossed = false;
        try
        {
            for ( Map.Entry<String, Integer> version : mapVersions.entrySet( ) )
            {
                if ( isPending( version.getKey( ), version.getValue( ) ) )
                {
                    _queue.remove( version.getValue( ) );
                }
                else
                {
                    LOGGER.debug( "The update {} of the index crossed a newer one, it is done again", version.getKey( ) );
                    if ( version.getKey( ).startsWith( FORM + SEPARATOR ) || version.getKey( ).startsWith( RANGE + SEPARATOR ) )
                    {
                        // not a new request : the other reindexings of the form keep their ids, or they would go on crossing each other
                        replace( version.getKey( ) );
                    }
                    else
                    {
                        record( version.getKey( ) );
                    }
                    bCrossed = true;
                }
            }
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
        }
        return bCrossed;
    }

    /**
     * Finds the forms whose slots are being indexed again, or will be, on any instance
     *
     * @param collIdForm
     *            the ids of the forms to look for
     * @return the ones that have a pending reindexing, of all their slots or of a range ; all of them when the queue cannot be read : a slot is then written
     *         once more, but no change is lost
     */
    static Set<Integer> findReindexedForms( Collection<Integer> collIdForm )
    {
        Set<Integer> setReindexed = new HashSet<>( );
        try
        {
            for ( IndexerAction action : _queue.list( ) )
            {
                collIdForm.stream( ).filter( nIdForm -> isReindexing( action, nIdForm ) ).forEach( setReindexed::add );
            }
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
            setReindexed.addAll( collIdForm );
        }
        return setReindexed;
    }

    /**
     * Ends an indexing of slots that succeeded : removes their actions, except those of the slots that a reindexing of their form may overwrite with older data.
     * To be called after the write : the action of a reindexing is missing for a moment when a new request replaces it.
     *
     * @param listIds
     *            the ids given by {@link #begin(Collection)}
     * @param mapIdForm
     *            the id of the form of each slot written
     * @param setReindexed
     *            the forms found by {@link #findReindexedForms(Collection)} between the reading of the slots and their write
     * @return whether the caller must wake up the daemon : a reindexing ended before the write of the slots, its end does not do them again
     */
    static boolean doneSlots( Collection<Integer> listIds, Map<Integer, Integer> mapIdForm, Set<Integer> setReindexed )
    {
        Set<Integer> setStillReindexed = findReindexedForms( new HashSet<>( mapIdForm.values( ) ) );
        Set<Integer> setDone = new HashSet<>( listIds );
        boolean bEnded = false;
        try
        {
            for ( Map.Entry<Integer, Integer> slot : mapIdForm.entrySet( ) )
            {
                boolean bStillReindexed = setStillReindexed.contains( slot.getValue( ) );
                if ( bStillReindexed || setReindexed.contains( slot.getValue( ) ) )
                {
                    String strKey = key( SLOT, slot.getKey( ) );
                    IndexerAction action = _queue.find( strKey );
                    if ( action == null )
                    {
                        _queue.add( strKey );
                    }
                    else
                    {
                        setDone.remove( action.getId( ) );
                    }
                    bEnded |= !bStillReindexed;
                }
            }
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
            return false;
        }
        done( setDone );
        return bEnded && !AppointmentIndexReplayService.isReplaying( );
    }

    /**
     * Reads the actions that an indexing will do. To be called before the data are read.
     *
     * @param listKeys
     *            the keys of the resources
     * @return the ids of the actions, for {@link #done(Collection)}
     */
    static List<Integer> begin( Collection<String> listKeys )
    {
        List<Integer> listIds = new ArrayList<>( );
        try
        {
            for ( String strKey : listKeys )
            {
                IndexerAction action = _queue.find( strKey );
                if ( action != null )
                {
                    listIds.add( action.getId( ) );
                }
            }
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
        }
        return listIds;
    }

    /**
     * Removes the actions of an indexing that succeeded
     *
     * @param listIds
     *            the ids given by {@link #begin(Collection)}
     */
    static void done( Collection<Integer> listIds )
    {
        try
        {
            listIds.forEach( _queue::remove );
        }
        catch( RuntimeException e )
        {
            queueFailed( e );
        }
    }

    /**
     * @param strKey
     *            the key of the resource
     * @return whether an update of the resource is still to be done
     */
    static boolean isPending( String strKey )
    {
        return _queue.find( strKey ) != null;
    }

    /**
     * @param strKey
     *            the key of a resource
     * @param nIdAction
     *            the id of an action
     * @return whether this action of the resource is still in the queue
     */
    static boolean isPending( String strKey, int nIdAction )
    {
        IndexerAction action = _queue.find( strKey );
        return action != null && action.getId( ) == nIdAction;
    }

    /** @return all the actions */
    static List<IndexerAction> list( )
    {
        return _queue.list( );
    }

    /**
     * Logs that the queue cannot be used : the indexing goes on without it
     *
     * @param e
     *            the error
     */
    private static void queueFailed( RuntimeException e )
    {
        LOGGER.debug( "The queue of the updates of the index cannot be used", e );
        REPEATED_ERRORS.errorWithoutException( KEY_QUEUE, "The queue of the updates of the appointment index cannot be used (" + RepeatedErrorLog.describe( e )
                + ") : an update that fails now will not be done again", e );
    }
}
