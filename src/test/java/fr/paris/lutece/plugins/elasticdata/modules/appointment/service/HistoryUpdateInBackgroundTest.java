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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fr.paris.lutece.plugins.appointment.business.appointment.Appointment;
import fr.paris.lutece.plugins.elasticdata.business.IndexerAction;
import fr.paris.lutece.portal.business.event.ResourceEvent;
import fr.paris.lutece.portal.service.event.EventAction;
import fr.paris.lutece.portal.service.event.Type.TypeQualifier;
import fr.paris.lutece.test.LuteceTestCase;
import jakarta.enterprise.inject.spi.CDI;

/**
 * An action of the workflow records the update of the index, and does not wait for it
 */
public class HistoryUpdateInBackgroundTest extends LuteceTestCase
{
    /** no such appointment : the indexing reads its action, then fails before it calls Elasticsearch */
    private static final int ID_APPOINTMENT = 987654321;
    private static final String KEY = PendingIndexActions.key( PendingIndexActions.HISTORY, ID_APPOINTMENT );

    private RecordingQueue _queue;
    private PendingIndexActions.Queue _previousQueue;

    /** Keeps the threads that use the table */
    private static class RecordingQueue extends PendingIndexActionsTest.MemoryQueue
    {
        private final List<Thread> _listAdd = new CopyOnWriteArrayList<>( );
        private final List<Thread> _listRead = new CopyOnWriteArrayList<>( );

        @Override
        public synchronized IndexerAction find( String strKey )
        {
            IndexerAction action = super.find( strKey );
            if ( action != null )
            {
                _listRead.add( Thread.currentThread( ) );
            }
            return action;
        }

        @Override
        public synchronized boolean add( String strKey )
        {
            _listAdd.add( Thread.currentThread( ) );
            return super.add( strKey );
        }
    }

    @BeforeEach
    void replaceQueue( )
    {
        _previousQueue = PendingIndexActions._queue;
        _queue = new RecordingQueue( );
        PendingIndexActions._queue = _queue;
    }

    @AfterEach
    void restoreQueue( )
    {
        PendingIndexActions._queue = _previousQueue;
    }

    @Test
    public void testTheActionOfTheUserDoesNotIndex( ) throws InterruptedException
    {
        CDI.current( ).getBeanManager( ).getEvent( ).select( ResourceEvent.class, new TypeQualifier( EventAction.UPDATE ) )
                .fire( new ResourceEvent( String.valueOf( ID_APPOINTMENT ), Appointment.APPOINTMENT_RESOURCE_TYPE, 0 ) );

        assertEquals( List.of( Thread.currentThread( ) ), _queue._listAdd, "recorded before the end of the action" );
        for ( int i = 0; i < 100 && _queue._listRead.isEmpty( ); i++ )
        {
            TimeUnit.MILLISECONDS.sleep( 50 );
        }
        assertEquals( 1, _queue._listRead.size( ), "indexed once" );
        assertNotSame( Thread.currentThread( ), _queue._listRead.get( 0 ), "indexed in the background" );
        assertNotNull( _queue.find( KEY ), "the failed update stays in the queue" );
    }
}
